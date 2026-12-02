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

import dev.yorkie.document.Document
import dev.yorkie.document.json.JsonArray
import dev.yorkie.document.json.TreeBuilder.element
import dev.yorkie.document.json.TreeBuilder.text
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** The write helpers against a real [Document], read back the way the app reads a room. */
class ChatDocumentsTest {

    private val docs = mutableListOf<Document>()
    private val now = Date(1794996000000)

    @AfterTest
    fun tearDown() = docs.forEach { it.close() }

    private fun message(id: String) = Message(
        Reply(id, "u1", "Ari", "blue", id, isoTime(now)),
        reactions = EMOJIS.associateWith { emptySet() },
        replies = emptyList(),
    )

    private suspend fun channelDoc(key: String = "test-channel"): Document {
        val doc = Document(key).also(docs::add)
        doc.updateAsync { root, _ -> writeMessage(root.setNewArray("messages"), message("m1")) }
            .await().getOrThrow()
        return doc
    }

    private suspend fun Document.read() =
        readMessages((Json.parseToJsonElement(getRoot().toJson()) as JsonObject)["messages"])

    private fun reply(id: String, text: String = id) =
        Reply(id, "u1", "Ari", "blue", text, isoTime(now))

    @Test
    fun test_a_written_message_reads_back_with_an_empty_object_per_emoji() = runTest {
        val doc = channelDoc()
        val m = doc.read().single()
        assertEquals("m1", m.id)
        assertEquals(EMOJIS, m.reactions.keys.toList())
        assertEquals(emptySet(), m.reactions["👍"])
    }

    @Test
    fun test_the_stored_shape_matches_the_js_example() = runTest {
        val json = Json.parseToJsonElement(channelDoc().getRoot().toJson()).jsonObject
        val m = (json["messages"] as kotlinx.serialization.json.JsonArray).single().jsonObject
        assertEquals(
            setOf("id", "userId", "name", "color", "text", "at", "reactions", "replies"),
            m.keys,
        )
        assertEquals(EMOJIS.toSet(), m["reactions"]!!.jsonObject.keys)
        assertEquals("[]", m["replies"].toString())
    }

    @Test
    fun test_toggle_reaction_counts_each_person_once_and_keeps_an_emptied_emoji() = runTest {
        val doc = channelDoc()
        suspend fun toggle(user: String) =
            doc.updateAsync { root, _ -> toggleReaction(root, "m1", "👍", user) }.await()
        toggle("u1")
        toggle("u2")
        assertEquals(setOf("u1", "u2"), doc.read().single().reactions["👍"])
        toggle("u1")
        assertEquals(setOf("u2"), doc.read().single().reactions["👍"])
        toggle("u2")
        assertEquals(emptySet(), doc.read().single().reactions["👍"])
        assertEquals(EMOJIS, doc.read().single().reactions.keys.toList())
    }

    @Test
    fun test_toggle_reaction_ignores_an_emoji_outside_the_set() = runTest {
        val doc = channelDoc()
        doc.updateAsync { root, _ -> toggleReaction(root, "m1", "🦄", "u1") }.await()
        assertNull(doc.read().single().reactions["🦄"])
        assertEquals(false, "🦄" in doc.getRoot().toJson())
    }

    @Test
    fun test_add_reply_appends_to_the_matching_message_only() = runTest {
        val doc = channelDoc()
        doc.updateAsync { root, _ ->
            addReply(root, "m1", reply("r1"))
            addReply(root, "missing", reply("r2"))
        }.await()
        assertEquals(listOf("r1"), doc.read().single().replies.map { it.id })
    }

    @Test
    fun test_add_reply_and_add_message_report_whether_they_wrote() = runTest {
        val doc = channelDoc()
        val results = mutableListOf<Boolean>()
        doc.updateAsync { root, _ ->
            results += addReply(root, "m1", reply("r1"))
            results += addReply(root, "trimmed", reply("r2"))
            results += addMessage(root, message("m2"))
        }.await().getOrThrow()
        assertEquals(listOf(true, false, true), results)

        val noList = Document("test-no-list").also(docs::add)
        var added = true
        noList.updateAsync { root, _ -> added = addMessage(root, message("m1")) }.await()
        assertEquals(false, added)
    }

    @Test
    fun test_add_message_keeps_the_newest_messages_max_messages() = runTest {
        val doc = Document("test-trim").also(docs::add)
        doc.updateAsync { root, _ -> root.setNewArray("messages") }.await()
        for (i in 0..MESSAGES_MAX) {
            doc.updateAsync { root, _ -> addMessage(root, message("m$i")) }.await()
        }
        val messages = doc.read()
        assertEquals(MESSAGES_MAX, messages.size)
        assertEquals("m1", messages.first().id)
    }

    @Test
    fun test_writes_to_a_malformed_message_are_skipped_instead_of_throwing() = runTest {
        val doc = Document("test-bad").also(docs::add)
        doc.updateAsync { root, _ ->
            val messages: JsonArray = root.setNewArray("messages")
            messages.putNewObject()["id"] = "bad" // a message without a reactions or replies object
            messages.put("not an object")
        }.await().getOrThrow()
        val result = doc.updateAsync { root, _ ->
            toggleReaction(root, "bad", "👍", "u1")
            addReply(root, "bad", reply("r1"))
        }.await()
        assertNotNull(result.getOrNull())
    }

    @Test
    fun test_the_seed_is_one_message_per_channel_from_the_yorkie_author() = runTest {
        val doc = Document("test-seed").also(docs::add)
        doc.updateAsync { root, _ ->
            writeMessage(root.setNewArray("messages"), seedMessage("design", now))
        }.await()
        val m = doc.read().single()
        assertEquals("yorkie", m.reply.userId)
        assertEquals(SEED_TEXT["design"], m.reply.text)
    }

    @Test
    fun test_a_room_with_a_quoted_tree_and_control_characters_still_parses_and_reads() = runTest {
        val hostileText = "a \"quote\" \\ \u0001 \u001f"
        val doc = channelDoc("test-hostile")
        doc.updateAsync { root, _ ->
            root.setNewTree(
                "tree",
                element("doc") { element("p") { text { "tree \"quote\" \\ back \u0001" } } },
            )
            val hostile = message("it's").copy(reply = reply("it's", hostileText))
            addMessage(root, hostile)
        }.await()
        val parsed = parseRoot(doc.getRoot().toJson())
        assertNotNull(parsed)
        val messages = readMessages(parsed["messages"])
        assertEquals(listOf("m1", "it's"), messages.map { it.id })
        assertEquals(cleanText(hostileText), messages.last().reply.text)
    }
}
