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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChatPresenceCodecTest {

    private val channels = setOf("general", "design")

    private fun raw(vararg pairs: Pair<String, String>) = mapOf(
        "userId" to "3f2c9a10-0000-4000-8000-000000000001",
        "name" to "Ari",
        "color" to "blue",
        "joinedAt" to "2026-11-18T10:00:00.000Z",
        "channelId" to "general",
        "typing" to "false",
    ) + pairs

    @Test
    fun test_presence_round_trips_through_the_map_form() {
        val p = ChatPresence("a-b", "Ari", "green", "2026-11-18T10:00:00.000Z", "design", true)
        assertEquals(p, readPresence(presenceMapOf(p), channels))
    }

    @Test
    fun test_typing_is_true_only_for_the_text_true() {
        assertEquals(true, readPresence(raw("typing" to "true"), channels)!!.typing)
        assertEquals(false, readPresence(raw("typing" to "1"), channels)!!.typing)
        assertEquals(false, readPresence(raw("typing" to "yes"), channels)!!.typing)
    }

    @Test
    fun test_hostile_fields_are_repaired_and_a_missing_user_id_is_dropped() {
        val p = readPresence(
            raw(
                "name" to "\u202E" + "n".repeat(80),
                "color" to "orange",
                "joinedAt" to "yesterday",
                "channelId" to "../etc",
            ),
            channels,
        )!!
        assertEquals(NAME_MAX, p.name.codePointCount(0, p.name.length))
        assertEquals("blue", p.color)
        assertEquals(UNKNOWN_JOINED_AT, p.joinedAt)
        assertEquals("", p.channelId)
        assertNull(readPresence(raw("userId" to ""), channels))
        assertNull(readPresence(mapOf("name" to "Ari"), channels))
    }

    @Test
    fun test_a_repeated_user_id_keeps_the_first_entry() {
        val people = readPeople(listOf(raw("name" to "Ari"), raw("name" to "Ben")), channels)
        assertEquals(listOf("Ari"), people.map { it.name })
    }
}
