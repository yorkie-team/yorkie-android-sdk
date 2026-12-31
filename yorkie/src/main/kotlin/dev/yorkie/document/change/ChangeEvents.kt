package dev.yorkie.document.change

import dev.yorkie.util.YorkieException
import dev.yorkie.util.YorkieException.Code.ErrInvalidArgument
import dev.yorkie.util.checkYorkieError
import java.math.BigDecimal
import java.math.BigInteger

/**
 * The name the server advertises in [ChangePack.capabilities] when it delivers a change's
 * events through the project's `DocumentChangeEvent` event webhook. Absence means a pushed
 * event is silently dropped, so events are not sent without it.
 */
internal const val CHANGE_EVENTS_CAPABILITY = "change-events"

/** The most events one change may carry. */
internal const val MAX_CHANGE_EVENTS = 10

/** The longest an event type may be. */
internal const val MAX_CHANGE_EVENT_TYPE_LENGTH = 64

/** The largest an event payload may be, as UTF-8 JSON text. */
internal const val MAX_CHANGE_EVENT_PAYLOAD_BYTES = 4096

/** The deepest a payload may nest, so that serializing it cannot overflow the stack. */
private const val MAX_CHANGE_EVENT_PAYLOAD_DEPTH = 100

private val ChangeEventTypeRegex = Regex("[a-z0-9][a-z0-9._-]*")

/**
 * An app-defined notice passed to [dev.yorkie.document.Document.updateAsync].
 *
 * @property type the kind of the event, such as `comment.mention`: 1 to 64 characters of
 * `a-z`, `0-9`, `.`, `_` and `-`, starting with a letter or a digit.
 * @property payload the content of the event: null, a [String], a [Boolean], a finite number
 * ([Int], [Long], [Short], [Byte], [Double], [Float], [BigInteger] or [BigDecimal]), or a [Map]
 * with [String] keys, a [Collection] or an [Array] of these, nested up to 100 levels. It may
 * take up to 4096 bytes as UTF-8 JSON text.
 */
public class ChangeEventInput(
    public val type: String,
    public val payload: Any?,
)

/**
 * The options of [dev.yorkie.document.Document.updateAsync].
 *
 * @property message a description of the change.
 * @property events app-defined notices attached to the change, at most 10. They need a server
 * that advertises the `change-events` capability; check
 * [dev.yorkie.document.Document.supportsChangeEvents] first.
 * @property skipHistory skips recording this change on the undo/redo history stacks when true.
 */
public class UpdateOptions @JvmOverloads constructor(
    public val message: String? = null,
    public val events: List<ChangeEventInput> = emptyList(),
    public val skipHistory: Boolean = false,
)

/**
 * An app-defined notice attached to a [Change], in the form it travels in: the payload is
 * already JSON text. A server with the `change-events` capability delivers it through the event
 * webhook after the change is stored, and never stores or returns it.
 */
internal data class ChangeEvent(val type: String, val payload: String)

/**
 * Validates these events against the limits the server enforces and returns them with their
 * payloads serialized. Throws [ErrInvalidArgument] on the first violation. Ports JS
 * `toChangeEvents` (yorkie-js-sdk#1599).
 */
internal fun List<ChangeEventInput>.toChangeEvents(): List<ChangeEvent> {
    checkYorkieError(
        size <= MAX_CHANGE_EVENTS,
        YorkieException(ErrInvalidArgument, "too many change events: $size > $MAX_CHANGE_EVENTS"),
    )
    return mapIndexed { index, event ->
        checkYorkieError(
            event.type.length <= MAX_CHANGE_EVENT_TYPE_LENGTH &&
                ChangeEventTypeRegex.matches(event.type),
            YorkieException(
                ErrInvalidArgument,
                "change event $index has an invalid type: it must be " +
                    "1-$MAX_CHANGE_EVENT_TYPE_LENGTH characters of $ChangeEventTypeRegex",
            ),
        )
        val payload = try {
            buildString { appendJson(event.payload, emptyList()) }.also {
                val size = it.toByteArray(Charsets.UTF_8).size
                require(size <= MAX_CHANGE_EVENT_PAYLOAD_BYTES) { TOO_LARGE }
            }
        } catch (e: IllegalArgumentException) {
            throw YorkieException(
                ErrInvalidArgument,
                "change event $index has an invalid payload: ${e.message}",
            )
        }
        ChangeEvent(event.type, payload)
    }
}

private const val TOO_LARGE = "it is larger than $MAX_CHANGE_EVENT_PAYLOAD_BYTES bytes"

/**
 * Appends [value] as JSON text. Throws [IllegalArgumentException] for a value JSON has no form
 * for, and as soon as the text is certain to exceed the size limit; the message names the
 * value's class only, never its content. [parents] are the containers being written, to reject
 * a cyclic one.
 */
private fun StringBuilder.appendJson(value: Any?, parents: List<Any>) {
    // A character takes at least one byte in UTF-8.
    require(length <= MAX_CHANGE_EVENT_PAYLOAD_BYTES) { TOO_LARGE }
    when (value) {
        null -> append("null")
        is String -> appendJsonString(value)
        is Boolean -> append(value)
        is Double -> appendFinite(value, value.isFinite())
        is Float -> appendFinite(value, value.isFinite())
        is Int, is Long, is Short, is Byte, is BigInteger, is BigDecimal -> append(value)
        is Map<*, *> -> {
            val nested = parents.enter(value)
            append('{')
            value.entries.forEachIndexed { index, (key, item) ->
                if (index > 0) append(',')
                appendJsonString(requireNotNull(key as? String) { "a key is not a String" })
                append(':')
                appendJson(item, nested)
            }
            append('}')
        }

        is Collection<*> -> appendJsonArray(value, parents.enter(value))
        is Array<*> -> appendJsonArray(value.asList(), parents.enter(value))
        else -> throw IllegalArgumentException("unsupported ${value.javaClass.name}")
    }
}

private fun StringBuilder.appendFinite(value: Number, isFinite: Boolean) {
    require(isFinite) { "a number is not finite" }
    append(value)
}

private fun StringBuilder.appendJsonArray(items: Collection<*>, parents: List<Any>) {
    append('[')
    items.forEachIndexed { index, item ->
        if (index > 0) append(',')
        appendJson(item, parents)
    }
    append(']')
}

private fun List<Any>.enter(container: Any): List<Any> {
    require(none { it === container }) { "a container holds itself" }
    require(size < MAX_CHANGE_EVENT_PAYLOAD_DEPTH) { "it nests too deeply" }
    return this + container
}

private fun StringBuilder.appendJsonString(value: String) {
    append('"')
    value.forEachIndexed { index, char ->
        when {
            char == '"' || char == '\\' -> append('\\').append(char)
            char == '\n' -> append("\\n")
            char == '\r' -> append("\\r")
            char == '\t' -> append("\\t")
            char < ' ' || value.isLoneSurrogateAt(index) -> {
                append("\\u").append(char.code.toString(16).padStart(4, '0'))
            }

            else -> append(char)
        }
    }
    append('"')
}

/** Half of a surrogate pair has no UTF-8 form, so it is escaped, as `JSON.stringify` does. */
private fun String.isLoneSurrogateAt(index: Int): Boolean {
    val char = this[index]
    return when {
        char.isHighSurrogate() -> getOrNull(index + 1)?.isLowSurrogate() != true
        char.isLowSurrogate() -> getOrNull(index - 1)?.isHighSurrogate() != true
        else -> false
    }
}
