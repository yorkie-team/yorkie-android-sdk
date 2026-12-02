/*
 * Copyright 2026 The Yorkie Authors. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.yorkie.example.chat.data

import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.random.Random
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * The data rules of the chat example. They mirror yorkie-js-sdk `examples/react-chat/src/model.ts`
 * so that an Android client and the JS example can share one room. This file has no Android or
 * Yorkie document dependency, so it is unit tested on the JVM.
 */

/** The colors a person can have. Orange is the brand's and stays out. */
val PEER_COLORS = listOf("blue", "green", "purple", "yellow", "red")

/** The color of the `Yorkie` guide author. Only that author uses it. */
const val AUTHOR_COLOR = "orange"

const val TEXT_MAX = 500
const val MESSAGES_MAX = 200
const val NAME_MAX = 24
const val CHANNEL_NAME_MAX = 32

// Read-side caps on a public room. JS has none of these three: a message, a reply, a reaction
// key or a user id of any size or count is drawn there. Android caps them so one hostile
// document cannot make a phone draw thousands of rows.
/** A render cap: the thread draws the newest [REPLIES_MAX] replies, the rest stay in the doc. */
const val REPLIES_MAX = 200
const val REACTORS_MAX = 100
const val ID_MAX = 64
val EMOJIS = listOf("👍", "🎉", "👀", "❤️", "😂")

/** The server's document key rule is `^[a-z0-9-]{4,120}$`; channel keys add `-<id>` (id <= 32). */
private val ROOM_KEY_RULE = Regex("^[a-z0-9-]{4,120}$")
const val ROOM_PREFIX_MAX = 87
private val CHANNEL_ID_RULE = Regex("^[a-z0-9-]{1,32}$")

/** JSON `true`, `false`, `null` and numbers (RFC 8259): sent as those types, not as text. */
private val JSON_NON_STRING =
    Regex("^(true|false|null|-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?)$")

/**
 * Whether [id] may name a channel. Besides the document key rule, it must round-trip as presence
 * text: an id that is valid JSON (`123`, `-1`, `true`, `null`) would reach JS peers as a number,
 * boolean or null, and Android's `Map<String, String>` presence cannot send it as a string (a JSON
 * string literal is encoded again, so peers read the quotes too). JS has no such rule, so a JS
 * room with such a channel shows it without that channel here.
 */
fun isUsableChannelId(id: String): Boolean =
    CHANNEL_ID_RULE.matches(id) && !id.startsWith("\"") && !JSON_NON_STRING.matches(id)

private val NAMES =
    listOf("Ari", "Ben", "Cleo", "Dana", "Eli", "Fern", "Gus", "Hana", "Ivo", "June")

/** A reply in a thread. The `Yorkie` guide message is the only orange one. */
data class Reply(
    val id: String,
    val userId: String,
    val name: String,
    val color: String,
    val text: String,
    /** Sender's clock as an ISO string, for display only; an empty string means unknown. */
    val at: String,
)

/** A message in a channel. `reactions[emoji]` holds the ids of the people who reacted. */
data class Message(
    val reply: Reply,
    val reactions: Map<String, Set<String>>,
    val replies: List<Reply>,
) {
    val id: String get() = reply.id
}

data class ChannelInfo(val id: String, val name: String)

/** What every person publishes on the workspace document's presence. */
data class ChatPresence(
    val userId: String,
    val name: String,
    val color: String,
    /** When this device joined (ISO). On a name or color clash the earlier keeps it. */
    val joinedAt: String,
    val channelId: String,
    val typing: Boolean,
)

val DEFAULT_CHANNELS = listOf(
    ChannelInfo("general", "general"),
    ChannelInfo("design", "design"),
    ChannelInfo("random", "random"),
)

/**
 * The first message of each channel. The seed is shared data: whoever creates the day's document
 * first writes it, so these strings must stay byte-identical to `seedText` in `model.ts` (and to
 * the iOS example). UI hints that need Android wording belong in the UI, not here.
 */
val SEED_TEXT = mapOf(
    "general" to "Welcome! Open this page in another tab to chat with yourself, react to this " +
        "message from both at once, then take one tab offline and keep typing.",
    "design" to "Share mockups and feedback here.",
    "random" to "Anything goes.",
)

private const val SEED_FALLBACK = "Say hello."

// Control characters, the zero-width space, direction marks, line/paragraph separators, bidi
// embeddings and isolates, and the BOM. Kept: line breaks, tabs (the blank collapse turns them
// into spaces) and the zero-width (non-)joiners, which compound emoji and some scripts need.
// Plain code checks, not a regex character class: the JVM and Android's ICU regex engines differ
// on unicode escapes, and this file must behave the same on both.
private fun isUnsafe(c: Char): Boolean = when (c.code) {
    in 0x00..0x08, in 0x0b..0x1f, in 0x7f..0x9f -> true
    0x200b, 0x200e, 0x200f, in 0x2028..0x202e, in 0x2066..0x2069, 0xfeff -> true
    else -> false
}

/** Whether JS `\s` matches [c] (Unicode white space, plus the BOM, which is already removed). */
private fun isJsSpace(c: Char): Boolean =
    c.isWhitespace() || Character.isSpaceChar(c) || c.code == 0xfeff

private val CR_LF = Regex("\r\n?")
private val AROUND_BREAKS = Regex(" *\n *")
private val MANY_BREAKS = Regex("\n{3,}")

/** Trims like JS `String.prototype.trim`: Unicode whitespace and the BOM. */
private fun String.trimJs() = trim { isJsSpace(it) }

/** Replaces each run of blanks other than line breaks by one space. */
private fun collapseBlanks(s: String): String = buildString {
    var inBlank = false
    for (c in s) {
        if (c != '\n' && isJsSpace(c)) {
            if (!inBlank) append(' ')
            inBlank = true
        } else {
            inBlank = false
            append(c)
        }
    }
}

/**
 * Returns [raw] with unsafe characters removed, runs of blanks collapsed (line breaks kept, at
 * most two in a row), and trimmed.
 */
fun normalizeText(raw: String): String = raw
    .replace(CR_LF, "\n")
    .filterNot(::isUnsafe)
    .let(::collapseBlanks)
    .replace(AROUND_BREAKS, "\n")
    .replace(MANY_BREAKS, "\n\n")
    .trimJs()

/** Returns [raw] as it may be sent: normalized and cut to [TEXT_MAX] code points, or null. */
fun cleanText(raw: String): String? = toSendable(normalizeText(raw))

/** Cuts already normalized text to [TEXT_MAX] code points; null when nothing is left. */
fun toSendable(normalized: String): String? = cutCodePoints(normalized, TEXT_MAX).trimJs()
    .ifEmpty { null }

/** Cuts [s] to at most [max] code points (JS `[...s].slice(0, max)`, not UTF-16 units). */
fun cutCodePoints(s: String, max: Int): String {
    val count = s.codePointCount(0, s.length)
    if (count <= max) return s
    return s.substring(0, s.offsetByCodePoints(0, max))
}

private fun isoFormat() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
    timeZone = TimeZone.getTimeZone("UTC")
    isLenient = false
}

/** An ISO-8601 UTC time with milliseconds, the same shape as JS `Date.toISOString()`. */
fun isoTime(now: Date = Date()): String = isoFormat().format(now)

/** The time in [s], or null when it is not one this example could have written. */
fun parseTime(s: String): Date? {
    if (s.isEmpty()) return null
    val pos = ParsePosition(0)
    val date = isoFormat().parse(s, pos)
    return date?.takeIf { pos.index == s.length }
}

/** Whether [s] is a usable time (what JS `Date.parse` would accept for our own writes). */
fun isValidTime(s: String) = parseTime(s) != null

/**
 * The key every document of this room starts with: [key] (the `key` intent extra) when it is a
 * usable document key, else `react-chat-<YYYYMMDD>` (UTC) so everyone opening the example on the
 * same day shares one workspace. An unusable [key] is ignored, not repaired.
 */
fun roomPrefix(key: String?, now: Date): String {
    if (key != null && key.length <= ROOM_PREFIX_MAX && ROOM_KEY_RULE.matches(key)) return key
    val day = SimpleDateFormat("yyyyMMdd", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    return "react-chat-${day.format(now)}"
}

/** Whether [key] is a usable room key (see [roomPrefix]). */
fun isUsableRoomKey(key: String) = key.length <= ROOM_PREFIX_MAX && ROOM_KEY_RULE.matches(key)

fun channelKey(prefix: String, channelId: String) = "$prefix-$channelId"

/** A random id. A UUID always has hyphens, so it is never valid JSON in presence. */
fun newId(): String = UUID.randomUUID().toString()

/** Makes a new person for this launch. Kept in memory only. */
fun makeUser(random: Random = Random.Default, now: Date = Date()) = ChatPresence(
    userId = newId(),
    name = NAMES[random.nextInt(NAMES.size)],
    color = PEER_COLORS[random.nextInt(PEER_COLORS.size)],
    joinedAt = isoTime(now),
    channelId = DEFAULT_CHANNELS.first().id,
    typing = false,
)

/** Whether [other] keeps its name and color when it collides with [me]. */
private fun outranks(other: ChatPresence, me: ChatPresence): Boolean {
    if (other.joinedAt != me.joinedAt) return other.joinedAt < me.joinedAt
    return other.userId < me.userId
}

/**
 * The name and color [me] should have among [others]. Random picks can collide, and panes that open
 * together cannot see each other yet when they pick, so every client checks again as people
 * arrive: on a collision the one who joined later moves to a name or color nobody has (ties go by
 * `userId`), so all clients settle the same way.
 */
fun resolveIdentity(me: ChatPresence, others: List<ChatPresence>): Pair<String, String> {
    val seniors = others.filter { outranks(it, me) }
    val usedNames = others.map { it.name }.toSet()
    val usedColors = others.map { it.color }.toSet()
    val name = if (seniors.any { it.name == me.name }) {
        NAMES.firstOrNull { it !in usedNames } ?: me.name
    } else {
        me.name
    }
    val color = if (seniors.any { it.color == me.color }) {
        PEER_COLORS.firstOrNull { it !in usedColors } ?: me.color
    } else {
        me.color
    }
    return name to color
}

/**
 * The presence a clash is resolved from: [self] when it is in the presence map, else [published]
 * (the identity this client last published, kept up to date by the caller) once the document is
 * [attached]. The map lacks our own entry before the attach lands and when the watch ends, and
 * did for a whole session on SDK builds without the re-attach repair (a new document of a key the
 * client attached before lost its own presence to the earlier session's Clear). Resolving from
 * what was published is correct then, and it is never a guess such as the identity picked at
 * launch once a different one has been published. Before the attach nothing has been published,
 * so there is nothing to resolve.
 */
fun clashInput(
    self: ChatPresence?,
    published: ChatPresence,
    attached: Boolean,
): ChatPresence? = self ?: published.takeIf { attached }

/**
 * The name and color to publish next, or null when nothing should be published. Idempotent, so a
 * stream of presence updates cannot make it publish in a loop:
 *  - [self] is this client's own presence ([clashInput]); with none, nothing is decided.
 *  - nothing is published when the resolved identity is what [self] already holds, or what was
 *    already published ([lastPut]) and has not been read back yet.
 */
fun nextIdentity(
    self: ChatPresence?,
    others: List<ChatPresence>,
    lastPut: Pair<String, String>?,
): Pair<String, String>? {
    if (self == null) return null
    val resolved = resolveIdentity(self, others)
    if (resolved == self.name to self.color || resolved == lastPut) return null
    return resolved
}

/** The seed message of [channelId], written by the `Yorkie` guide author. */
fun seedMessage(channelId: String, now: Date = Date()) = Message(
    reply = Reply(
        id = "seed-$channelId",
        userId = "yorkie",
        name = "Yorkie",
        color = AUTHOR_COLOR,
        text = SEED_TEXT[channelId] ?: SEED_FALLBACK,
        at = isoTime(now),
    ),
    reactions = EMOJIS.associateWith { emptySet() },
    replies = emptyList(),
)

// ---- Reading a public room -------------------------------------------------------------------
// The room is public and any client can write any shape, so everything read from a document goes
// through these functions, which drop or repair malformed entries instead of throwing.

private fun JsonElement?.asRecord() = this as? JsonObject
private fun JsonElement?.asList() = this as? JsonArray
private fun JsonElement?.asString(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun cleanName(raw: String?, max: Int): String? =
    raw?.let { cleanText(it) }?.let { cutCodePoints(it, max) }?.ifEmpty { null }

private fun readColor(raw: String?) =
    raw?.takeIf { it in PEER_COLORS || it == AUTHOR_COLOR } ?: PEER_COLORS.first()

private fun readReply(raw: JsonElement?): Reply? {
    val obj = raw.asRecord() ?: return null
    val id = obj["id"].asString()?.takeIf { it.length <= ID_MAX } ?: return null
    val at = obj["at"].asString().orEmpty()
    return Reply(
        id = id,
        userId = obj["userId"].asString()?.takeIf { it.length <= ID_MAX }.orEmpty(),
        name = cleanName(obj["name"].asString(), NAME_MAX) ?: "Someone",
        color = readColor(obj["color"].asString()),
        // Remote text gets the same cleanup and cap as text typed here.
        text = obj["text"].asString()?.let { cleanText(it) }.orEmpty(),
        at = if (isValidTime(at)) at else "",
    )
}

/**
 * A stored message as it may be drawn, or null when it cannot be. Only the fixed emoji set is
 * kept, since a key is drawn as a chip label and another client could store any string there.
 */
fun readMessage(raw: JsonElement?): Message? {
    val base = readReply(raw) ?: return null
    val obj = raw.asRecord() ?: return null
    val reactions = mutableMapOf<String, Set<String>>()
    obj["reactions"].asRecord()?.forEach { (emoji, people) ->
        val record = people.asRecord()
        if (emoji in EMOJIS && record != null) {
            reactions[emoji] = record.keys.filter { it.length <= ID_MAX }.take(REACTORS_MAX).toSet()
        }
    }
    val replies = uniqueById(obj["replies"].asList()?.map(::readReply).orEmpty()) { it.id }
        .takeLast(REPLIES_MAX)
    return Message(base, reactions, replies)
}

/**
 * The document JSON ([dev.yorkie.document.Document.toJson]) as an object, or null when it cannot
 * be parsed. Callers keep their last good state on null instead of drawing an empty room. A
 * `NaN` or `Infinity` Double anywhere in the document makes `toJson` emit the bare word (as JS
 * does), which is not JSON, so that room keeps the stale state until the value is gone.
 */
fun parseRoot(json: String): JsonObject? = try {
    Json.parseToJsonElement(json) as? JsonObject
} catch (e: kotlinx.serialization.SerializationException) {
    null
} catch (e: IllegalArgumentException) {
    null
}

/** A channel's stored messages as they may be drawn, the newest [MESSAGES_MAX]. */
fun readMessages(raw: JsonElement?): List<Message> =
    uniqueById(raw.asList()?.map(::readMessage).orEmpty()) { it.id }.takeLast(MESSAGES_MAX)

/** Drops missing entries and any entry whose id came earlier. */
private fun <T : Any> uniqueById(list: List<T?>, idOf: (T) -> String): List<T> {
    val seen = mutableSetOf<String>()
    return list.filterNotNull().filter { seen.add(idOf(it)) }
}

/**
 * The workspace's stored channel list as it may be used: ids that can go into a document key,
 * falling back to [DEFAULT_CHANNELS] when nothing usable is stored.
 */
fun readChannels(raw: JsonElement?): List<ChannelInfo> {
    val list = raw.asList() ?: return DEFAULT_CHANNELS
    val seen = mutableSetOf<String>()
    val out = mutableListOf<ChannelInfo>()
    for (c in list) {
        val id = c.asRecord()?.get("id").asString() ?: continue
        if (!isUsableChannelId(id) || !seen.add(id)) continue
        val name = cleanName(c.asRecord()?.get("name").asString(), CHANNEL_NAME_MAX) ?: id
        out.add(ChannelInfo(id, name))
    }
    return out.ifEmpty { DEFAULT_CHANNELS }
}

/**
 * The channel to open first: [requested] when the workspace lists it, else the first listed one
 * (JS shows `channels[0]` when the open id is not in the list).
 */
fun initialChannelId(channels: List<ChannelInfo>, requested: String): String =
    channels.find { it.id == requested }?.id ?: channels.first().id

/**
 * The channel to move to when the stored list no longer has [openId], or null when nothing should
 * move yet: a switch is under way, the client is offline, or no channel is ready. The caller runs
 * this again when the switch or the reconnect ends, so a list that arrived meanwhile is not lost.
 */
fun reconcileTarget(
    channels: List<ChannelInfo>,
    openId: String,
    offline: Boolean,
    switching: Boolean,
    ready: Boolean,
): String? {
    if (offline || switching || !ready || channels.any { it.id == openId }) return null
    return channels.first().id
}

/** The header label of the open channel: its listed name, or its id marked removed. */
fun openChannelLabel(channels: List<ChannelInfo>, openId: String): String =
    channels.find { it.id == openId }?.name ?: "$openId (removed)"
