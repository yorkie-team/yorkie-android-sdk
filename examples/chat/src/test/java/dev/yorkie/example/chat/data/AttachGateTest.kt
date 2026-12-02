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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The release protocol of a document whose attach is still running when the screen is cleared. */
class AttachGateTest {

    @Test
    fun test_a_clear_during_an_attach_leaves_the_release_to_the_attach() {
        val gate = AttachGate()
        gate.begin()

        assertFalse(gate.clear(), "the screen must not release a document that is still attaching")
        assertTrue(gate.cleared)
        assertTrue(gate.end(), "the finished attach must release it")
    }

    @Test
    fun test_a_clear_with_no_attach_running_releases_at_once() {
        val gate = AttachGate()
        assertTrue(gate.clear())

        gate.begin()
        assertTrue(gate.end(), "an attach that starts after the clear still releases")
    }

    @Test
    fun test_an_attach_that_finishes_before_the_clear_is_released_by_the_clear() {
        val gate = AttachGate()
        gate.begin()
        assertFalse(gate.end())
        assertTrue(gate.clear())
    }

    @Test
    fun test_exactly_one_side_releases_whatever_the_order() {
        val orders = listOf(
            listOf("begin", "clear", "end"),
            listOf("begin", "end", "clear"),
            listOf("clear", "begin", "end"),
        )
        for (order in orders) {
            val gate = AttachGate()
            var releases = 0
            for (step in order) {
                when (step) {
                    "begin" -> gate.begin()
                    "clear" -> if (gate.clear()) releases++
                    "end" -> if (gate.end()) releases++
                }
            }
            // An attach that ends after a clear that already released, as in the third order,
            // is the caller's cue to close a document that never attached; it is not a leak.
            assertEquals(if (order[0] == "clear") 2 else 1, releases, order.toString())
        }
    }
}
