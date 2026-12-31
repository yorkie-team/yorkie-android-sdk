package dev.yorkie.core

import com.connectrpc.Code
import com.connectrpc.ConnectException
import com.google.rpc.ErrorInfo
import dev.yorkie.util.YorkieException
import dev.yorkie.util.YorkieException.Code.ErrChangeTooLarge
import dev.yorkie.util.YorkieException.Code.ErrClientNotActivated
import dev.yorkie.util.YorkieException.Code.ErrClientNotFound
import dev.yorkie.util.YorkieException.Code.ErrDocumentSizeExceedsLimit
import dev.yorkie.util.YorkieException.Code.ErrPermissionDenied
import dev.yorkie.util.YorkieException.Code.ErrTooManyAttachments
import dev.yorkie.util.YorkieException.Code.ErrTooManySubscribers
import dev.yorkie.util.YorkieException.Code.ErrUnauthenticated
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** Ports JS `retryable_test.ts` (yorkie-js-sdk#1595). */
class RetryableTest {

    /** A server error carrying [yorkieCode] in the detail `errorCodeOf` reads. */
    private fun serverError(yorkieCode: YorkieException.Code, connectCode: Code) =
        mockk<ConnectException>(relaxed = true) {
            every { code } returns connectCode
            every { cause } returns null
            every { unpackedDetails(ErrorInfo::class) } returns listOf(
                ErrorInfo.newBuilder().putMetadata("code", yorkieCode.codeString).build(),
            )
        }

    @Test
    fun `retries the transport failures`() {
        listOf(
            Code.CANCELED,
            Code.UNKNOWN,
            Code.RESOURCE_EXHAUSTED,
            Code.UNAVAILABLE,
            // What connect-kotlin reports for a SocketTimeoutException.
            Code.DEADLINE_EXCEEDED,
        ).forEach {
            assertTrue(isRetryableError(ConnectException(it)), "$it")
        }
    }

    @Test
    fun `does not retry a request refused on its content or on a project limit`() {
        // The server sends these as RESOURCE_EXHAUSTED, a transport code that is otherwise
        // retried.
        listOf(ErrDocumentSizeExceedsLimit, ErrChangeTooLarge, ErrTooManyAttachments).forEach {
            assertFalse(isRetryableError(serverError(it, Code.RESOURCE_EXHAUSTED)), "$it")
        }
    }

    @Test
    fun `retries ErrUnauthenticated and ErrTooManySubscribers`() {
        // Neither Connect code is a transport one, so the Yorkie code decides.
        assertTrue(isRetryableError(serverError(ErrUnauthenticated, Code.UNAUTHENTICATED)))
        assertTrue(isRetryableError(serverError(ErrTooManySubscribers, Code.FAILED_PRECONDITION)))
    }

    @Test
    fun `does not retry any other server error`() {
        assertFalse(isRetryableError(serverError(ErrPermissionDenied, Code.PERMISSION_DENIED)))
        assertFalse(isRetryableError(serverError(ErrClientNotFound, Code.NOT_FOUND)))
        assertFalse(isRetryableError(ConnectException(Code.INVALID_ARGUMENT)))
    }

    @Test
    fun `retries an injector's rejection whatever its class`() {
        // A token API that is itself a Connect service rejects with its own codes; they say
        // nothing about the Yorkie server.
        val rejection = ConnectException(Code.INTERNAL_ERROR)
        markInjectorError(rejection)
        assertTrue(isRetryableError(rejection))
        assertFalse(isRetryableError(ConnectException(Code.INTERNAL_ERROR)))

        // The copy coroutines may rethrow has the original as its cause.
        assertTrue(
            isRetryableError(ConnectException(Code.INTERNAL_ERROR, exception = rejection)),
        )

        // A YorkieException is how an injector says the failure is final.
        val final = YorkieException(ErrPermissionDenied, "signed out")
        markInjectorError(final)
        assertFalse(isRetryableError(final))
    }

    @Test
    fun `classifies the injector's rejection inside connect-kotlin's wrapper`() {
        // The revision calls return the wrapper itself.
        fun wrapped(rejection: Throwable) =
            ConnectException(Code.UNKNOWN, exception = AuthTokenInjectorException(rejection))

        assertFalse(isRetryableError(wrapped(YorkieException(ErrPermissionDenied, "signed out"))))
        assertTrue(isRetryableError(wrapped(YorkieException(ErrUnauthenticated, "no token"))))
        assertTrue(isRetryableError(wrapped(IOException("token api unavailable"))))
        assertTrue(isRetryableError(wrapped(ConnectException(Code.INTERNAL_ERROR))))
    }

    @Test
    fun `does not retry an SDK misuse, except ErrUnauthenticated`() {
        assertFalse(isRetryableError(YorkieException(ErrClientNotActivated, "inactive")))
        assertTrue(isRetryableError(YorkieException(ErrUnauthenticated, "no token")))
    }

    @Test
    fun `retries an error from outside the SDK`() {
        assertTrue(isRetryableError(IllegalStateException("token api unavailable")))
        assertTrue(isRetryableError(IOException("failed to connect")))
    }
}
