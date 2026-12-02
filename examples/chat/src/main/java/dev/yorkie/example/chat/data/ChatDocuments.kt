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

import dev.yorkie.core.InitialRoot
import dev.yorkie.document.json.JsonArray
import dev.yorkie.document.json.JsonObject
import dev.yorkie.document.json.JsonPrimitive
import java.util.Date

/*
 * Writes to the shared documents. Nested values are built inside one `Document.updateAsync`, so a
 * message is one atomic change, as `root.messages.push({...})` is in the JS example. Every lookup
 * tolerates a malformed entry (the room is public) and skips it instead of throwing.
 */

private fun JsonObject.putText(key: String, value: String) = set(key, value)

/** Appends [r] to [array] as an object with the reply fields. */
private fun writeReply(array: JsonArray, r: Reply) {
    array.putNewObject().writeReplyFields(r)
}

private fun JsonObject.writeReplyFields(r: Reply) {
    putText("id", r.id)
    putText("userId", r.userId)
    putText("name", r.name)
    putText("color", r.color)
    putText("text", r.text)
    putText("at", r.at)
}

/**
 * Appends [m] to [messages]. `reactions` gets one empty object per emoji up front: if the first
 * reaction created `reactions[emoji]`, two people reacting at once would both create that key and
 * only one would survive. With the objects already there, each writes its own `userId` key inside.
 */
fun writeMessage(messages: JsonArray, m: Message) {
    val obj = messages.putNewObject()
    obj.writeReplyFields(m.reply)
    val reactions = obj.setNewObject("reactions")
    EMOJIS.forEach { emoji ->
        val people = reactions.setNewObject(emoji)
        m.reactions[emoji].orEmpty().forEach { people[it] = true }
    }
    val replies = obj.setNewArray("replies")
    m.replies.forEach { writeReply(replies, it) }
}

private fun JsonObject.messages(): JsonArray? = getOrNull("messages") as? JsonArray

/**
 * Appends [m] to the channel root and drops the oldest past [MESSAGES_MAX]. Two clients trimming at
 * once can leave a few over the cap; the next send trims them. Returns false, writing nothing,
 * when the channel has no message list.
 */
fun addMessage(root: JsonObject, m: Message): Boolean {
    val messages = root.messages() ?: return false
    writeMessage(messages, m)
    while (messages.size > MESSAGES_MAX) messages.removeAt(0)
    return true
}

/** The stored message with [messageId], or null when it is gone or malformed. */
private fun JsonArray.findMessage(messageId: String): JsonObject? = firstNotNullOfOrNull {
    (it as? JsonObject)?.takeIf { m -> m.stringOrNull("id") == messageId }
}

private fun JsonObject.stringOrNull(key: String): String? =
    (getOrNull(key) as? JsonPrimitive)?.value as? String

/**
 * Appends [r] to the thread of [messageId]. Returns false, writing nothing, when the message is
 * gone (trimmed, or never there) or malformed.
 */
fun addReply(
    root: JsonObject,
    messageId: String,
    r: Reply,
): Boolean {
    val replies = root.messages()?.findMessage(messageId)?.getOrNull("replies") as? JsonArray
        ?: return false
    writeReply(replies, r)
    return true
}

/**
 * Adds or removes [userId]'s [emoji] on [messageId]. The emoji object must already exist (see
 * [writeMessage]); one that is missing or not an object is left alone, and so is an emoji outside
 * the fixed set.
 */
fun toggleReaction(
    root: JsonObject,
    messageId: String,
    emoji: String,
    userId: String,
) {
    if (emoji !in EMOJIS) return
    val reactions = root.messages()?.findMessage(messageId)?.getOrNull("reactions") as? JsonObject
    val people = reactions?.getOrNull(emoji) as? JsonObject ?: return
    if (userId in people.keys) people.remove(userId) else people[userId] = true
}

/**
 * The first content of a channel document for the day, passed as `initialRoot`. It sets `messages`
 * as one value, so two clients creating the document at once end up with one array, not two.
 */
fun channelInitialRoot(channelId: String, now: Date = Date()): InitialRoot = mapOf(
    "messages" to { key ->
        writeMessage(setNewArray(key), seedMessage(channelId, now))
    },
)

/** The workspace document's first content: the channel list. */
fun workspaceInitialRoot(): InitialRoot = mapOf(
    "channels" to { key ->
        val channels = setNewArray(key)
        DEFAULT_CHANNELS.forEach { c ->
            val obj = channels.putNewObject()
            obj.putText("id", c.id)
            obj.putText("name", c.name)
        }
    },
)
