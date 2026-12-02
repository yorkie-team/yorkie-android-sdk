package dev.yorkie.document.presence

import dev.yorkie.document.change.ChangeContext

/**
 * [DocPresence] represents a proxy for the Presence to be manipulated from the outside.
 */
public class DocPresence internal constructor(
    private val changeContext: ChangeContext,
    initialPresence: P,
) {
    private val presence = initialPresence.toMutableMap()

    /**
     * Sets the given presence [data] values (text). Values are JSON-encoded on the wire and
     * read back as the same text: valid JSON objects, arrays, numbers, booleans and `null` are
     * sent as is, any other text is sent as the JSON string it stands for.
     *
     * Note that text which is itself valid JSON and not a string literal (a number, `true`,
     * `false`, `null`, an object or an array: `123`, `true`, `null`, `[1]`) always goes on the
     * wire as that JSON type, so JS and iOS peers read a number, boolean, null, array or object,
     * not a string. Through this `Map<String, String>` API there is no way to send such text as
     * a JSON string. Text that starts with a quote is JSON-encoded again, so `"\"123\""` goes on
     * the wire as a string of five characters (the quotes included) and reads back exactly as
     * set.
     */
    public fun put(data: Map<String, String>) {
        presence.putAll(data)
        // Always records a provisional full Put -- NEVER decides Put vs Patch here.
        // `Document`'s commit-time decision (D2, spec 040) does that, immediately
        // before this context's change is appended to `localChanges`: the updater
        // is a suspend lambda, so the server's advertised capability can flip while
        // it is suspended, and reading it here would race that window (ported
        // determination vs JS `b50f8900` #1477's `Channel.set`, which decides
        // eagerly since JS has no such suspension). `presencePatchKeys` accumulates
        // so a Patch rewrite -- if the commit-time decision allows one -- carries
        // every key touched across however many `put()` calls this update made.
        changeContext.presencePatchKeys += data.keys
        changeContext.presenceChange = PresenceChange.Put(presence.toMap())
    }

    public fun clear() {
        presence.clear()
        changeContext.presencePatchKeys.clear()
        // CJ-MED-1 (round 4 fix): raises the context's baseless flag so a put() later in
        // this SAME update cannot be rewritten into a Patch at commit time -- see
        // ChangeContext.presenceBaseless's doc.
        changeContext.presenceBaseless = true
        changeContext.presenceChange = PresenceChange.Clear
    }
}

internal sealed interface PresenceChange {

    data class Put(val presence: Map<String, String>) : PresenceChange

    data object Clear : PresenceChange

    /**
     * [Patch] carries only the keys that changed since the sender's previous
     * presence. [presence] holds just those keys; [full] is the whole merged
     * presence known only to the sender that produced this patch locally --
     * `null` when decoded off the wire (a patch received from a pull never
     * carries `full`; see [dev.yorkie.api.toPresenceChange]). Sent only to a
     * server that advertises the "presence-patch" capability on `ChangePack`
     * (ported from JS `b50f8900` #1477).
     */
    data class Patch(val presence: Map<String, String>, val full: Map<String, String>?) :
        PresenceChange
}
