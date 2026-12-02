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

import java.util.Date
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Ports of the pure parts of yorkie-js-sdk `examples/react-chat/src/model.test.ts`. */
class ChatModelTest {

    private val now = Date(1794996000000) // 2026-11-18T10:00:00Z

    private fun person(
        userId: String,
        name: String,
        color: String,
        joinedAt: String = "2026-11-18T10:00:00.000Z",
    ) = ChatPresence(userId, name, color, joinedAt, "general", false)

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun stored(id: String, extra: JsonObject.() -> Map<String, JsonElement> = { mapOf() }) =
        JsonObject(
            mapOf(
                "id" to JsonPrimitive(id),
                "userId" to JsonPrimitive("u1"),
                "name" to JsonPrimitive("Ari"),
                "color" to JsonPrimitive("blue"),
                "text" to JsonPrimitive(id),
                "at" to JsonPrimitive("2026-11-18T10:00:00.000Z"),
                "reactions" to JsonObject(EMOJIS.associateWith { JsonObject(emptyMap()) }),
                "replies" to JsonArray(emptyList()),
            ) + JsonObject(emptyMap()).extra(),
        )

    // ---- cleanText ----

    @Test
    fun test_clean_text_strips_control_characters_and_collapses_blanks() {
        assertEquals("ab c", cleanText("  a\u0000b   c "))
    }

    @Test
    fun test_clean_text_counts_what_would_be_sent_before_cutting() {
        assertEquals(1, normalizeText(" ".repeat(400) + "a" + " \n".repeat(300)).codePointCount())
    }

    @Test
    fun test_clean_text_turns_tabs_into_spaces() {
        assertEquals("a b", cleanText("a\tb"))
    }

    @Test
    fun test_clean_text_keeps_compound_emoji_whole() {
        assertEquals("👩‍💻 🏳️‍🌈", cleanText("👩‍💻 🏳️‍🌈"))
    }

    @Test
    fun test_clean_text_keeps_line_breaks_at_most_one_blank_line() {
        assertEquals("a\nb\n\nc", cleanText("a \n b\n\n\n\nc"))
    }

    @Test
    fun test_clean_text_strips_direction_overrides() {
        assertEquals("x", cleanText("\u202Ex"))
    }

    @Test
    fun test_clean_text_returns_null_for_blank_input() {
        assertNull(cleanText("   "))
        assertNull(cleanText("\u200b\u202E"))
    }

    @Test
    fun test_clean_text_keeps_at_most_500_code_points() {
        assertEquals(500, cleanText("가".repeat(600))!!.codePointCount())
        assertEquals(500, cleanText("😀".repeat(600))!!.codePointCount())
    }

    private fun String.codePointCount() = codePointCount(0, length)

    // ---- keys ----

    @Test
    fun test_room_prefix_uses_the_utc_date_by_default() {
        assertEquals("react-chat-20261118", roomPrefix(null, now))
        assertEquals("react-chat-20261118", roomPrefix("", now))
    }

    @Test
    fun test_room_prefix_lets_a_valid_key_override_the_prefix() {
        assertEquals("team-room", roomPrefix("team-room", now))
        assertEquals("a".repeat(87), roomPrefix("a".repeat(87), now))
    }

    @Test
    fun test_room_prefix_ignores_an_unusable_key_instead_of_repairing_it() {
        val daily = "react-chat-20261118"
        assertEquals(daily, roomPrefix("abc", now))
        assertEquals(daily, roomPrefix("Team-Room", now))
        assertEquals(daily, roomPrefix("team_room", now))
        assertEquals(daily, roomPrefix("../x/y/z", now))
        assertEquals(daily, roomPrefix("a".repeat(88), now))
    }

    @Test
    fun test_channel_key_suffixes_the_channel_id() {
        assertEquals("team-design", channelKey("team", "design"))
    }

    @Test
    fun test_the_longest_channel_key_still_fits_the_server_rule() {
        val key = channelKey("a".repeat(ROOM_PREFIX_MAX), "b".repeat(32))
        assertTrue(Regex("^[a-z0-9-]{4,120}$").matches(key))
    }

    @Test
    fun test_iso_time_has_the_shape_of_js_to_iso_string() {
        assertEquals("2026-11-18T10:00:00.000Z", isoTime(now))
    }

    // ---- identity ----

    @Test
    fun test_make_user_picks_from_the_person_colors_and_never_orange() {
        val first = object : Random() {
            override fun nextBits(bitCount: Int) = 0
        }
        assertEquals("blue", makeUser(first).color)
        assertEquals("Ari", makeUser(first).name)
        repeat(100) { assertNotEquals(AUTHOR_COLOR, makeUser().color) }
    }

    @Test
    fun test_make_user_ids_are_hyphenated_so_they_are_never_json() {
        assertTrue(makeUser().userId.contains('-'))
    }

    @Test
    fun test_resolve_identity_keeps_a_free_name_and_color() {
        assertEquals(
            "Ari" to "blue",
            resolveIdentity(person("b", "Ari", "blue"), listOf(person("a", "Ben", "green"))),
        )
    }

    @Test
    fun test_resolve_identity_moves_the_later_joiner_off_a_clash() {
        val early = person("z", "Ari", "blue", "2026-11-18T10:00:00.000Z")
        val late = person("a", "Ari", "blue", "2026-11-18T10:00:01.000Z")
        assertEquals("Ari" to "blue", resolveIdentity(early, listOf(late)))
        assertEquals("Ben" to "green", resolveIdentity(late, listOf(early)))
    }

    @Test
    fun test_resolve_identity_breaks_a_tie_by_user_id_so_both_agree() {
        val a = person("a", "Gus", "yellow")
        val b = person("b", "Gus", "blue")
        assertEquals("Gus", resolveIdentity(a, listOf(b)).first)
        assertNotEquals("Gus", resolveIdentity(b, listOf(a)).first)
        assertEquals("blue", resolveIdentity(b, listOf(a)).second)
    }

    @Test
    fun test_resolve_identity_keeps_its_color_when_every_color_is_taken() {
        val others = PEER_COLORS.mapIndexed { i, c -> person("0$i", "P$i", c) }
        assertEquals("red", resolveIdentity(person("z", "Ari", "red"), others).second)
    }

    // ---- seed ----

    @Test
    fun test_the_seed_strings_are_byte_identical_to_the_js_model() {
        // Shared data: whoever creates the day's document first writes it. Keep in sync with
        // `seedText` in yorkie-js-sdk examples/react-chat/src/model.ts and the iOS example.
        assertEquals(
            "Welcome! Open this page in another tab to chat with yourself, react to this " +
                "message from both at once, then take one tab offline and keep typing.",
            SEED_TEXT["general"],
        )
        assertEquals("Share mockups and feedback here.", SEED_TEXT["design"])
        assertEquals("Anything goes.", SEED_TEXT["random"])
        assertEquals(setOf("general", "design", "random"), SEED_TEXT.keys)
    }

    @Test
    fun test_seed_message_starts_with_an_empty_object_per_emoji() {
        val seed = seedMessage("general", now)
        assertEquals(listOf("👍", "🎉", "👀", "❤️", "😂"), seed.reactions.keys.toList())
        assertEquals("yorkie", seed.reply.userId)
        assertEquals("orange", seed.reply.color)
        assertEquals("seed-general", seed.id)
    }

    // ---- reading a public room ----

    @Test
    fun test_read_message_passes_a_well_formed_message_through() {
        val m = readMessage(stored("m1"))!!
        assertEquals("m1", m.id)
        assertEquals("Ari", m.reply.name)
        assertEquals(EMOJIS, m.reactions.keys.toList())
    }

    @Test
    fun test_read_message_drops_what_cannot_be_drawn() {
        assertNull(readMessage(null))
        assertNull(readMessage(JsonNull))
        assertNull(readMessage(json("""{"text":"no id"}""")))
        assertNull(readMessage(json("""{"id":3}""")))
    }

    @Test
    fun test_read_message_fills_in_missing_or_broken_fields() {
        val m = readMessage(json("""{"id":"x","at":1794928803603,"color":"teal"}"""))!!
        assertEquals("", m.reply.text)
        assertEquals("", m.reply.at)
        assertEquals("blue", m.reply.color)
        assertEquals("Someone", m.reply.name)
        assertEquals(emptyMap(), m.reactions)
        assertEquals(emptyList(), m.replies)
    }

    @Test
    fun test_read_message_cleans_and_caps_text_another_client_stored() {
        val m = readMessage(
            buildJsonObject {
                put("id", "x")
                put("text", "\u202E" + "a".repeat(900))
                put("name", "n".repeat(60))
            },
        )!!
        assertEquals(500, m.reply.text.codePointCount())
        assertTrue(m.reply.text.startsWith("a"))
        assertEquals(NAME_MAX, m.reply.name.codePointCount())
    }

    @Test
    fun test_read_message_keeps_only_the_fixed_emoji_set() {
        val m = readMessage(
            buildJsonObject {
                put("id", "x")
                put(
                    "reactions",
                    buildJsonObject {
                        put("👍", buildJsonObject { put("a", true) })
                        put("\u202E" + "x".repeat(50), buildJsonObject { put("b", true) })
                        put("😂", JsonPrimitive("not an object"))
                    },
                )
            },
        )!!
        assertEquals(listOf("👍"), m.reactions.keys.toList())
        assertEquals(setOf("a"), m.reactions["👍"])
    }

    @Test
    fun test_read_messages_drops_messages_and_replies_with_a_repeated_id() {
        val reply = buildJsonObject {
            put("id", "r")
            put("userId", "u")
            put("name", "A")
            put("color", "blue")
            put("text", "t")
            put("at", "")
        }
        val list = readMessages(
            buildJsonArray {
                add(
                    JsonObject(
                        stored("m") + (
                            "replies" to buildJsonArray {
                                add(reply)
                                add(reply)
                            }
                            ),
                    ),
                )
                add(stored("m"))
            },
        )
        assertEquals(1, list.size)
        assertEquals(1, list[0].replies.size)
    }

    @Test
    fun test_read_messages_reads_a_stored_list_and_skips_bad_entries() {
        val list = readMessages(
            buildJsonArray {
                add(stored("m1"))
                add(JsonPrimitive(3))
                add(JsonObject(emptyMap()))
            },
        )
        assertEquals(listOf("m1"), list.map { it.id })
    }

    @Test
    fun test_read_messages_treats_anything_but_a_list_as_empty() {
        assertEquals(emptyList(), readMessages(JsonObject(emptyMap())))
        assertEquals(emptyList(), readMessages(JsonPrimitive("x")))
        assertEquals(emptyList(), readMessages(null))
    }

    // ---- channels ----

    @Test
    fun test_read_channels_keeps_usable_channels() {
        assertEquals(
            listOf(ChannelInfo("ops", "ops")),
            readChannels(json("""[{"id":"ops","name":"ops"}]""")),
        )
    }

    @Test
    fun test_read_channels_drops_ids_that_cannot_go_into_a_key_and_duplicates() {
        assertEquals(
            listOf(ChannelInfo("ok", "ok")),
            readChannels(json("""[{"id":"ok"},{"id":"../x"},{},{"id":"ok"}]""")),
        )
    }

    @Test
    fun test_read_channels_falls_back_to_the_default_channels() {
        assertEquals(DEFAULT_CHANNELS, readChannels(JsonObject(emptyMap())))
        assertEquals(DEFAULT_CHANNELS, readChannels(json("[{}]")))
        assertEquals(DEFAULT_CHANNELS, readChannels(null))
    }

    // ---- caps and unreadable documents ----

    @Test
    fun test_read_messages_keeps_the_newest_messages_max() {
        val raw = buildJsonArray {
            repeat(MESSAGES_MAX + 50) { add(stored("m$it")) }
        }
        val list = readMessages(raw)
        assertEquals(MESSAGES_MAX, list.size)
        assertEquals("m50", list.first().id)
        assertEquals("m${MESSAGES_MAX + 49}", list.last().id)
    }

    @Test
    fun test_read_message_caps_replies_and_reactors_and_id_length() {
        val replies = buildJsonArray {
            repeat(REPLIES_MAX + 10) {
                add(buildJsonObject { put("id", "r$it") })
            }
        }
        val reactors = buildJsonObject {
            repeat(REACTORS_MAX + 10) { put("u$it", true) }
            put("x".repeat(ID_MAX + 1), true)
        }
        val m = readMessage(
            JsonObject(
                stored("m") + mapOf(
                    "replies" to replies,
                    "reactions" to buildJsonObject { put("👍", reactors) },
                ),
            ),
        )!!
        assertEquals(REPLIES_MAX, m.replies.size)
        assertEquals("r10", m.replies.first().id)
        assertEquals(REACTORS_MAX, m.reactions["👍"]!!.size)
        assertNull(readMessage(buildJsonObject { put("id", "x".repeat(ID_MAX + 1)) }))
        val longUser = buildJsonObject {
            put("id", "a")
            put("userId", "u".repeat(ID_MAX + 1))
        }
        assertEquals("", readMessage(longUser)!!.reply.userId)
    }

    @Test
    fun test_parse_root_returns_null_for_text_that_is_not_a_json_object() {
        assertNull(parseRoot("{\"messages\":[{\"text\":\"unterminated}"))
        assertNull(parseRoot(""))
        assertNull(parseRoot("[1,2]"))
        assertNull(parseRoot("\"just a string\""))
        assertEquals(setOf("a"), parseRoot("{\"a\":1}")!!.keys)
    }

    @Test
    fun test_read_channels_drops_ids_that_are_json_and_could_not_round_trip_as_presence() {
        val ids = listOf("123", "-1", "0", "true", "false", "null", "1e5", "12-3", "general", "a1")
        val raw = JsonArray(ids.map { buildJsonObject { put("id", it) } })
        // The same ids are checked against the SDK's PresenceValue.isJson in the yorkie module's
        // ChatChannelIdPresenceTest, which the example cannot call. "12-3", "general" and "a1" are not JSON; the rest would be read by peers as a number,
        // a boolean or null, and the presence API cannot send them as strings.
        assertEquals(listOf("12-3", "general", "a1"), readChannels(raw).map { it.id })
        assertTrue(isUsableChannelId("true-story"))
        assertTrue(!isUsableChannelId("\"x\""))
    }

    // ---- identity clash resolution over a stream of presence updates ----

    /** Drives [nextIdentity] the way the view model does: one decision per presence emission. */
    private class ClashDriver {
        var lastPut: Pair<String, String>? = null
        var puts = 0

        fun emit(self: ChatPresence?, others: List<ChatPresence>): Pair<String, String>? {
            val put = nextIdentity(self, others, lastPut)
            if (put != null) {
                lastPut = put
                puts++
            }
            return put
        }
    }

    private val senior = person("0", "Ari", "red", "2026-11-18T09:00:00.000Z")
    private val mine = person("z", "Ari", "red", "2026-11-18T10:00:00.000Z")

    @Test
    fun test_nothing_is_decided_while_our_own_presence_is_missing() {
        val driver = ClashDriver()
        repeat(100) { driver.emit(null, listOf(senior)) }
        assertEquals(0, driver.puts)
    }

    @Test
    fun test_a_clash_is_published_once_even_while_our_presence_is_stale() {
        // After a quick relaunch the map can keep showing the old identity for many emissions
        // (or this document's own entry is not found yet); each emission used to publish again.
        val driver = ClashDriver()
        val first = driver.emit(mine, listOf(senior))
        assertEquals("Ben" to "blue", first)
        repeat(200) { driver.emit(mine, listOf(senior)) }
        assertEquals(1, driver.puts)
    }

    @Test
    fun test_nothing_more_is_published_once_the_new_identity_is_read_back() {
        val driver = ClashDriver()
        driver.emit(mine, listOf(senior))
        val settled = mine.copy(name = "Ben", color = "blue")
        repeat(50) { driver.emit(settled, listOf(senior)) }
        assertEquals(1, driver.puts)
    }

    @Test
    fun test_a_later_clash_publishes_again() {
        val driver = ClashDriver()
        driver.emit(mine, listOf(senior))
        val settled = mine.copy(name = "Ben", color = "blue")
        val newcomer = person("1", "Ben", "blue", "2026-11-18T09:30:00.000Z")
        val next = driver.emit(settled, listOf(senior, newcomer))
        assertEquals(2, driver.puts)
        assertTrue(next != null && next != ("Ben" to "blue"))
    }

    @Test
    fun test_no_clash_publishes_nothing() {
        val driver = ClashDriver()
        repeat(20) { driver.emit(mine, listOf(person("0", "Cleo", "green"))) }
        assertEquals(0, driver.puts)
    }

    /**
     * Defensive: the view model's loop for a client whose own presence never shows up in the
     * presence map (what SDK builds without the re-attach repair did after a quick leave and
     * reopen): the decision is made from the identity last published, which the put updates, so
     * one put settles it.
     */
    @Test
    fun test_defensive_a_clash_settles_with_one_put_when_the_map_never_shows_our_entry() {
        var identity = mine.name to mine.color
        var lastPut: Pair<String, String>? = null
        var puts = 0
        repeat(200) { // an emission per watch or presence event; our own entry stays missing
            val published = mine.copy(name = identity.first, color = identity.second)
            val input = clashInput(null, published, attached = true)
            nextIdentity(input, listOf(senior), lastPut)?.let {
                lastPut = it
                identity = it
                puts++
            }
        }
        assertEquals(1, puts)
        assertEquals("Ben" to "blue", identity)
    }

    @Test
    fun test_nothing_is_resolved_before_the_document_is_attached() {
        val input = clashInput(null, mine, attached = false)
        assertEquals(null, input)
        assertEquals(null, nextIdentity(input, listOf(senior), null))
    }

    @Test
    fun test_our_own_entry_wins_over_the_published_stand_in() {
        val self = mine.copy(name = "Cleo", color = "green")
        assertEquals(self, clashInput(self, mine, attached = true))
    }

    @Test
    fun test_initial_channel_is_the_requested_one_when_listed_else_the_first() {
        val listed = listOf(ChannelInfo("design", "Design"), ChannelInfo("general", "General"))
        assertEquals("general", initialChannelId(listed, "general"))
        assertEquals("design", initialChannelId(listOf(ChannelInfo("design", "Design")), "general"))
    }
}
