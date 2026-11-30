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

/*
 * Chat presence as the Yorkie SDK stores it: `Map<String, String>`. The SDK JSON-encodes a value on
 * the wire unless it is already valid JSON that is not a string literal, so a JS peer reads:
 *  - `userId` (hyphenated UUID), `name`, `color`, `joinedAt` (ISO time) and `channelId` as strings:
 *    none of them is valid JSON, so each is sent as a JSON string;
 *  - `typing` as a boolean: "true" and "false" are valid JSON and go on the wire as they are.
 * Never put a value in presence that is valid JSON but must stay a string (digits-only text,
 * "null") and never a free-text field: names come from the fixed list in [makeUser]. There is no
 * way to send such a value as a string: a JSON string literal (`"123"`) is encoded again, so
 * peers would read the quote characters too. That is why [readChannels] drops channel ids that
 * are JSON, since the channel id is published in presence.
 */

/** The whole presence of [p], for `attachDocument(initialPresence = ...)`. */
fun presenceMapOf(p: ChatPresence): Map<String, String> = mapOf(
    "userId" to p.userId,
    "name" to p.name,
    "color" to p.color,
    "joinedAt" to p.joinedAt,
    "channelId" to p.channelId,
    "typing" to p.typing.toString(),
)

/** Sorts after every valid time, for a peer whose `joinedAt` cannot be read. */
const val UNKNOWN_JOINED_AT = "9999-12-31T23:59:59.999Z"

/**
 * One peer's presence as it may be used, or null when it has no usable `userId`. Presence is public
 * input and JS does not validate it, so every field is checked here: the name is cleaned and cut,
 * the color must be a person color, the channel must be a known one (else the peer is in none),
 * and `typing` is true only for the text "true".
 */
fun readPresence(raw: Map<String, String>, channelIds: Set<String>): ChatPresence? {
    val userId = raw["userId"]?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: return null
    return ChatPresence(
        userId = userId,
        name = raw["name"]?.let { cleanText(it) }?.let { cutCodePoints(it, NAME_MAX) }
            ?.ifEmpty { null } ?: "Someone",
        color = raw["color"]?.takeIf { it in PEER_COLORS } ?: PEER_COLORS.first(),
        joinedAt = raw["joinedAt"]?.takeIf { isValidTime(it) } ?: UNKNOWN_JOINED_AT,
        channelId = raw["channelId"]?.takeIf { it in channelIds }.orEmpty(),
        typing = raw["typing"] == "true",
    )
}

/** Everyone in [raw] as a list; a second entry with a repeated `userId` is dropped. */
fun readPeople(raw: Collection<Map<String, String>>, channelIds: Set<String>): List<ChatPresence> {
    val seen = mutableSetOf<String>()
    return raw.mapNotNull { readPresence(it, channelIds) }.filter { seen.add(it.userId) }
}
