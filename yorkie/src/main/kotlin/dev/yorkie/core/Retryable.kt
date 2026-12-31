package dev.yorkie.core

import com.connectrpc.Code
import com.connectrpc.ConnectException
import dev.yorkie.util.YorkieException
import dev.yorkie.util.YorkieException.Code.ErrChangeTooLarge
import dev.yorkie.util.YorkieException.Code.ErrDocumentSizeExceedsLimit
import dev.yorkie.util.YorkieException.Code.ErrTooManyAttachments
import dev.yorkie.util.YorkieException.Code.ErrTooManySubscribers
import dev.yorkie.util.YorkieException.Code.ErrUnauthenticated
import dev.yorkie.util.errorCodeOf
import java.lang.ref.WeakReference

/**
 * The errors [Client.Options.fetchAuthToken] threw, as [AuthTokenRefresher] recorded them.
 *
 * The type or code of such an error says nothing about the SDK: an injector may throw a
 * [ConnectException] of its own token client, whose code would otherwise read as a server
 * refusal. They are held weakly and compared by identity, so recording one neither leaks nor
 * alters it, and an equal error from elsewhere is not taken for it.
 */
private object InjectorErrors {
    private val errors = mutableListOf<WeakReference<Throwable>>()

    @Synchronized
    fun add(error: Throwable) {
        errors.removeAll { it.get() == null }
        if (errors.none { it.get() === error }) {
            errors += WeakReference(error)
        }
    }

    @Synchronized
    operator fun contains(error: Throwable): Boolean = errors.any { it.get() === error }
}

/** Records [error] as a rejection of [Client.Options.fetchAuthToken]. */
internal fun markInjectorError(error: Throwable) {
    InjectorErrors.add(error)
}

/**
 * Whether [markInjectorError] recorded this error. The direct cause counts too: coroutines
 * may rethrow a copy of an error whose cause is the original.
 */
private fun Throwable.isInjectorError(): Boolean =
    this in InjectorErrors || cause?.let { it in InjectorErrors } == true

/**
 * The server codes for a request refused on its content or on a project limit: the same request
 * is refused again. They are checked before the transport code, because the server sends some of
 * them as [Code.RESOURCE_EXHAUSTED].
 */
private val UnretryableCodes = setOf(
    ErrDocumentSizeExceedsLimit.codeString,
    ErrChangeTooLarge.codeString,
    ErrTooManyAttachments.codeString,
)

/**
 * Tells whether a failed one-shot call, such as [Client.activateAsync] or
 * [Client.attachDocument], may succeed if the app calls it again later without changing
 * anything. Pass it the exception of the call's failed result.
 *
 * It has no side effects: it neither refreshes the auth token nor deactivates the client, so an
 * app can use it to decide whether to schedule a retry.
 *
 * - A [YorkieException] is an SDK misuse or an invalid state and is not retryable, except
 *   [ErrUnauthenticated]. An app can throw one from [Client.Options.fetchAuthToken] to say that
 *   the failure is final, such as for a signed-out user.
 * - Any other error [Client.Options.fetchAuthToken] threw (a token endpoint returning 5xx or
 *   429, a network blip, a device that just woke up) is retryable whatever its type.
 * - A [ConnectException] is retryable when it is a transport failure ([Code.CANCELED],
 *   [Code.UNKNOWN], [Code.RESOURCE_EXHAUSTED], [Code.UNAVAILABLE], or [Code.DEADLINE_EXCEEDED]
 *   for a request that timed out, which JS does not list), when the token was refused
 *   (it is refreshed on the next call), or when the document has too many subscribers. A
 *   request refused on its content or on a project limit, and every other server error, is not.
 * - Any other error comes from outside the SDK and is retryable.
 */
public fun isRetryableError(error: Throwable): Boolean {
    // Some calls return connect-kotlin's wrapper around what the injector threw.
    val injectorError = error.unwrapInjectorError().takeIf { it !== error }
    val failure = injectorError ?: error
    if (failure is YorkieException) {
        return failure.code == ErrUnauthenticated
    }
    if (injectorError != null || error.isInjectorError() || error !is ConnectException) {
        return true
    }

    val yorkieCode = errorCodeOf(error)
    if (yorkieCode in UnretryableCodes) {
        return false
    }
    return when (error.code) {
        Code.CANCELED,
        Code.UNKNOWN,
        Code.RESOURCE_EXHAUSTED,
        Code.UNAVAILABLE,
        Code.DEADLINE_EXCEEDED,
        -> true

        else ->
            yorkieCode == ErrUnauthenticated.codeString ||
                yorkieCode == ErrTooManySubscribers.codeString
    }
}
