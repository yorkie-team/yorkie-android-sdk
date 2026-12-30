package dev.yorkie.core

import com.connectrpc.Code
import com.connectrpc.ConnectException
import com.connectrpc.Headers
import com.connectrpc.ResponseMessage
import dev.yorkie.api.v1.ActivateClientResponse
import dev.yorkie.core.MockYorkieService.Companion.TEST_KEY
import io.mockk.coEvery
import io.mockk.spyk
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * Ports JS `auth_refresh_test.ts` "Token refresh on activate" (yorkie-js-sdk#1595) against
 * [MockYorkieService]. The mock bypasses `authInterceptor`, so a refresh shows up as
 * [FORCE_REFRESH_HEADER] on the resend; see [AttachTokenRetryTest].
 */
class ActivateTokenRetryTest {

    private fun newClient(service: MockYorkieService, withInjector: Boolean = true) = Client(
        host = "0.0.0.0",
        options = Client.Options(
            key = TEST_KEY,
            apiKey = TEST_KEY,
            fetchAuthToken = if (withInjector) {
                { _ -> "token" }
            } else {
                null
            },
        ),
    ).also { it.service = service }

    private fun failure(cause: ConnectException) = ResponseMessage.Failure<ActivateClientResponse>(
        cause = cause,
        headers = emptyMap(),
        trailers = emptyMap(),
    )

    /**
     * Answers each `ActivateClient` with the next of [failures], then normally. Returns, per
     * request sent, whether it asked for a forced refresh.
     */
    private fun MockYorkieService.failActivations(
        vararg failures: ConnectException,
    ): List<Boolean> {
        val sent = mutableListOf<Boolean>()
        coEvery { activateClient(any(), any()) } coAnswers {
            sent += FORCE_REFRESH_HEADER in secondArg<Headers>()
            failures.getOrNull(sent.size - 1)?.let { failure(it) } ?: callOriginal()
        }
        return sent
    }

    @Test
    fun `resends ActivateClient once with the refreshed token`() = runBlocking<Unit> {
        val service = spyk(MockYorkieService())
        val client = newClient(service)
        val sent = service.failActivations(unauthenticatedConnectException())

        assertTrue(client.activateAsync().await().isSuccess)

        assertEquals(listOf(false, true), sent)
        assertTrue(client.isActive)
        assertFalse(client.shouldRefreshToken)
        client.deactivateAsync().await()
        client.close()
    }

    @Test
    fun `returns the second 401 without refreshing again`() = runBlocking<Unit> {
        val service = spyk(MockYorkieService())
        val client = newClient(service)
        val second = unauthenticatedConnectException()
        val sent = service.failActivations(unauthenticatedConnectException(), second)

        assertSame(second, client.activateAsync().await().exceptionOrNull())

        assertEquals(listOf(false, true), sent)
        assertFalse(client.isActive)
        assertTrue(client.shouldRefreshToken, "the next activation asks for a fresh token")
        client.close()
    }

    @Test
    fun `returns the injector's rejection of the refresh as is`() = runBlocking<Unit> {
        val service = spyk(MockYorkieService())
        val client = newClient(service)
        // A token API that is itself a Connect service can answer with a 401 of its own. Taken
        // for the server's, it would ask for one more refresh.
        val rejection = unauthenticatedConnectException()
        val sent = service.failActivations(
            unauthenticatedConnectException(),
            ConnectException(Code.UNKNOWN, exception = AuthTokenInjectorException(rejection)),
        )

        assertSame(rejection, client.activateAsync().await().exceptionOrNull())

        assertEquals(listOf(false, true), sent)
        assertFalse(client.isActive)
        client.close()
    }

    @Test
    fun `does not resend a 401 when no token injector is configured`() = runBlocking<Unit> {
        val service = spyk(MockYorkieService())
        val client = newClient(service, withInjector = false)
        val sent = service.failActivations(unauthenticatedConnectException())

        assertTrue(client.activateAsync().await().isFailure)

        assertEquals(listOf(false), sent)
        assertFalse(client.isActive)
        client.close()
    }

    @Test
    fun `the refresher marks a one-shot rejection as retryable at both call sites`() {
        // A code the SDK would otherwise read as a final server refusal.
        val blocking = ConnectException(Code.INTERNAL_ERROR)
        assertFalse(isRetryableError(blocking))
        assertFailsWith<AuthTokenInjectorException> {
            AuthTokenRefresher().token(isLoopRequest = false) { throw blocking }
        }
        assertTrue(isRetryableError(blocking))

        val suspending = ConnectException(Code.INTERNAL_ERROR)
        assertFailsWith<AuthTokenInjectorException> {
            runBlocking {
                AuthTokenRefresher().tokenSuspend(isLoopRequest = false) { throw suspending }
            }
        }
        assertTrue(isRetryableError(suspending))
    }
}
