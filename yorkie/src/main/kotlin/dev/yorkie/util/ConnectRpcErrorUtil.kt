package dev.yorkie.util

import com.connectrpc.Code
import com.connectrpc.ConnectException
import com.google.rpc.ErrorInfo
import dev.yorkie.util.YorkieException.Code.ErrChangeTooLarge
import dev.yorkie.util.YorkieException.Code.ErrClientNotActivated
import dev.yorkie.util.YorkieException.Code.ErrClientNotFound
import dev.yorkie.util.YorkieException.Code.ErrDocumentAlreadyAttached
import dev.yorkie.util.YorkieException.Code.ErrDocumentSizeExceedsLimit
import dev.yorkie.util.YorkieException.Code.ErrEpochMismatch
import dev.yorkie.util.YorkieException.Code.ErrTooManyAttachments
import dev.yorkie.util.YorkieException.Code.ErrTooManySubscribers
import dev.yorkie.util.YorkieException.Code.ErrUnauthenticated

/**
 * [handleConnectException] will return true if the given error is retryable.
 *
 * If caller want to handle the error about [ErrClientNotActivated] or [ErrClientNotFound],
 * then pass the lambda function to [handleError].
 */
internal suspend fun handleConnectException(
    exception: ConnectException?,
    handleError: (suspend (ConnectException) -> Unit)? = null,
): Boolean {
    val errorCode = exception?.code ?: return false

    // `errorCodeOf` is read FIRST, ahead of the generic RESOURCE_EXHAUSTED retry below:
    // a push answered with ErrDocumentSizeExceedsLimit or ErrChangeTooLarge carries that
    // gRPC status, but retrying can never succeed -- the server will refuse the exact
    // same change every time. A RESOURCE_EXHAUSTED that carries no Yorkie code at all
    // (e.g. a transport-level quota) is still retried below, unaffected. Ported
    // verbatim from yorkie-js-sdk `unretryableWriteCodes` (`29a81fe0`, #1462).
    val yorkieErrorCode = errorCodeOf(exception)

    if (yorkieErrorCode == ErrDocumentSizeExceedsLimit.codeString ||
        yorkieErrorCode == ErrChangeTooLarge.codeString
    ) {
        return false
    }

    if (errorCode == Code.CANCELED ||
        errorCode == Code.UNKNOWN ||
        errorCode == Code.RESOURCE_EXHAUSTED ||
        errorCode == Code.UNAVAILABLE
    ) {
        return true
    }

    if (yorkieErrorCode == ErrTooManySubscribers.codeString) {
        return true
    }

    if (yorkieErrorCode == ErrTooManyAttachments.codeString) {
        return false
    }

    // NOTE: ErrEpochMismatch means the document has been compacted on the server.
    // The client's checkpoint is stale, retrying yields the same result, so the
    // sync loop must stop. The user recovers by detaching and reattaching.
    if (yorkieErrorCode == ErrEpochMismatch.codeString) {
        return false
    }

    if (yorkieErrorCode == ErrClientNotActivated.codeString ||
        yorkieErrorCode == ErrClientNotFound.codeString ||
        yorkieErrorCode == ErrUnauthenticated.codeString
    ) {
        handleError?.invoke(exception)
    }
    return false
}

fun errorCodeOf(exception: ConnectException): String {
    return errorMetadataOf(exception)?.get("code").orEmpty()
}

fun errorMetadataOf(exception: ConnectException): Map<String, String>? {
    val infos = exception.unpackedDetails(ErrorInfo::class)
    return infos.firstOrNull()?.metadataMap
}

/**
 * Maps a server refusal of an attach that carries [ErrDocumentAlreadyAttached] to a
 * [YorkieException] with that code and the server's message. Any other failure is returned
 * unchanged.
 */
internal fun Throwable.toYorkieAttachFailure(): Throwable {
    val exception = this as? ConnectException ?: return this
    if (errorCodeOf(exception) != ErrDocumentAlreadyAttached.codeString) return this
    return YorkieException(
        ErrDocumentAlreadyAttached,
        exception.message?.takeIf { it.isNotBlank() } ?: "document is already attached",
    )
}
