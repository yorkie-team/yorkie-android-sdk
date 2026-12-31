package dev.yorkie.core

import android.util.Base64
import com.connectrpc.Code
import com.connectrpc.ConnectException
import com.connectrpc.ResponseMessage
import dev.yorkie.core.MockYorkieService.Companion.TEST_KEY
import dev.yorkie.document.Document
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * A 401 on `removeDocument` or a revision call makes the next request ask `fetchAuthToken` for a
 * fresh token, as [isRetryableError] promises, and leaves the client active.
 */
class OneShotTokenRefreshTest {

    @Before
    fun setUp() {
        mockkStatic(Base64::class)
        every { Base64.encodeToString(any(), any()) } answers {
            java.util.Base64.getEncoder().encodeToString(firstArg<ByteArray>())
        }
        every { Base64.decode(any<String>(), any()) } answers {
            java.util.Base64.getDecoder().decode(firstArg<String>())
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Base64::class)
    }

    private val calls: Map<String, suspend (Client, Document) -> Throwable?> = mapOf(
        "removeDocument" to { client, document ->
            client.removeDocument(document).await().exceptionOrNull()
        },
        "createRevision" to { client, document ->
            runCatching { client.createRevision(document, "v1").await() }.exceptionOrNull()
        },
        "listRevisions" to { client, document ->
            runCatching { client.listRevisions(document).await() }.exceptionOrNull()
        },
        "getRevision" to { client, document ->
            runCatching { client.getRevision(document, "r1").await() }.exceptionOrNull()
        },
        "restoreRevision" to { client, document ->
            runCatching { client.restoreRevision(document, "r1").await() }.exceptionOrNull()
        },
    )

    /** Fails each call with [error] and returns whether it asked for a token refresh. */
    private fun refreshRequested(error: () -> ConnectException): Map<String, Boolean> =
        runBlocking {
            calls.mapValues { (name, call) ->
                val service = spyk(MockYorkieService())
                val client = Client(
                    host = "0.0.0.0",
                    options = Client.Options(
                        key = TEST_KEY,
                        apiKey = TEST_KEY,
                        fetchAuthToken = { "token" },
                    ),
                ).also { it.service = service }
                client.activateAsync().await().getOrThrow()
                val document = Document("one-shot-refresh-$name")
                client.attachDocument(
                    document,
                    syncMode = Client.SyncMode.Manual,
                    disablePresence = true,
                ).await().getOrThrow()

                fun <T> failure() = ResponseMessage.Failure<T>(error(), emptyMap(), emptyMap())
                coEvery { service.removeDocument(any(), any()) } returns failure()
                coEvery { service.createRevision(any(), any()) } returns failure()
                coEvery { service.listRevisions(any(), any()) } returns failure()
                coEvery { service.getRevision(any(), any()) } returns failure()
                coEvery { service.restoreRevision(any(), any()) } returns failure()

                val thrown = call(client, document)
                assertTrue(thrown != null && isRetryableError(thrown), "$name: $thrown")
                assertTrue(client.isActive, name)
                client.shouldRefreshToken.also {
                    client.deactivateAsync().await()
                    client.close()
                    document.close()
                }
            }
        }

    @Test
    fun `a refused token is refreshed on the next call`() {
        assertEquals(
            calls.keys.associateWith { true },
            refreshRequested { unauthenticatedConnectException() },
        )
    }

    @Test
    fun `the injector's own 401 does not ask for a refresh`() {
        // The injector rejected; the server never saw the token.
        val requested = refreshRequested {
            ConnectException(
                Code.UNKNOWN,
                exception = AuthTokenInjectorException(unauthenticatedConnectException()),
            )
        }
        assertFalse(requested.values.any { it }, "$requested")
    }
}
