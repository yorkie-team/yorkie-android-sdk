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

import dev.yorkie.core.Client
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The ordering a quick leave and reopen needs: the next screen waits for the attach the old screen
 * left running and for the release queued after it, so it never attaches a key that is still
 * attached (`ErrAlreadyAttached`).
 */
class ChatClientHolderTest {

    private val client = Client(options = Client.Options(), host = "0.0.0.0")
    private val holder = ChatClientHolder(client)

    @AfterTest
    fun tearDown() = client.close()

    @Test
    fun test_nothing_pending_returns_at_once() = runBlocking {
        withTimeout(2_000) { holder.awaitReleased() }
    }

    @Test
    fun test_an_attach_in_flight_is_waited_for() = runBlocking {
        val attach = holder.trackAttach()
        val waiter = async(Dispatchers.Default) { holder.awaitReleased() }
        delay(100)
        assertFalse(waiter.isCompleted, "the waiter must not pass an attach that is running")

        attach.complete()
        withTimeout(2_000) { waiter.await() }
    }

    @Test
    fun test_a_release_queued_before_the_attach_is_done_is_waited_for_too() = runBlocking {
        val order = Collections.synchronizedList(mutableListOf<String>())
        val attach = holder.trackAttach()
        val waiter = async(Dispatchers.Default) {
            holder.awaitReleased()
            order += "next screen attaches"
        }
        // The old screen's attach ends: it queues the release, then reports it is finished.
        holder.release {
            delay(150)
            order += "released"
        }
        attach.complete()
        withTimeout(3_000) { waiter.await() }

        assertEquals(listOf("released", "next screen attaches"), order)
    }

    @Test
    fun test_the_callers_own_attach_is_not_waited_for() = runBlocking {
        val own = holder.trackAttach()
        withTimeout(2_000) { holder.awaitReleased(except = own) }
        assertTrue(own.isActive)
        assertTrue(own.complete())
    }

    @Test
    fun test_releases_run_one_after_the_other() = runBlocking {
        val order = Collections.synchronizedList(mutableListOf<String>())
        holder.release {
            delay(100)
            order += "first"
        }
        holder.release { order += "second" }
        withTimeout(3_000) { holder.awaitReleased() }
        assertEquals(listOf("first", "second"), order)
    }

    @Test
    fun test_a_key_with_no_retained_document_is_free() = runBlocking {
        assertTrue(holder.settle("free") { error("nothing to detach") })
    }

    @Test
    fun test_a_retained_document_stays_until_its_detach_works() = runBlocking {
        // An unactivated client: the document counts as no longer attached, so settle only closes.
        val doc = dev.yorkie.document.Document("retained-key")
        holder.retain(doc)
        assertTrue(holder.isRetained("retained-key"))
        assertTrue(holder.settle("retained-key") { error("not attached: no detach") })
        assertFalse(holder.isRetained("retained-key"))
    }

    /** A screen that records what it is told, like the view model. */
    private class FakeOwner(val name: String, val log: MutableList<String>) :
        ChatClientHolder.Owner {
        override fun handOver() {
            log += "$name handed over"
        }
    }

    @Test
    fun test_taking_over_hands_the_previous_owner_over_at_once() {
        val log = Collections.synchronizedList(mutableListOf<String>())
        val first = FakeOwner("first", log)
        val second = FakeOwner("second", log)

        holder.takeOver(first)
        assertEquals(emptyList(), log)
        holder.takeOver(second)
        assertEquals(listOf("first handed over"), log)
        // The first screen is cleared later; it is no longer the owner, so nothing changes.
        holder.relinquish(first)
        holder.takeOver(FakeOwner("third", log))
        assertEquals(listOf("first handed over", "second handed over"), log)
    }

    @Test
    fun test_a_hand_over_during_the_previous_owners_attach_waits_for_its_release() = runBlocking {
        // The old screen's attach is running when the new screen takes over. Its hand-over finds
        // nothing attached yet (the attach releases the document itself when it ends), and the
        // new screen's wait covers both the attach and the release queued after it.
        val order = Collections.synchronizedList(mutableListOf<String>())
        val attach = holder.trackAttach()
        val old = object : ChatClientHolder.Owner {
            override fun handOver() {
                order += "old handed over"
            }
        }
        holder.takeOver(old)
        holder.takeOver(FakeOwner("new", order))
        val waiter = async(Dispatchers.Default) {
            holder.awaitReleased()
            order += "new attaches"
        }
        delay(100)
        assertFalse(waiter.isCompleted)

        holder.release {
            delay(100)
            order += "old detached"
        }
        attach.complete()
        withTimeout(3_000) { waiter.await() }

        assertEquals(listOf("old handed over", "old detached", "new attaches"), order)
    }

    @Test
    fun test_a_hand_over_of_an_attached_owner_is_released_before_the_next_attach() = runBlocking {
        val order = Collections.synchronizedList(mutableListOf<String>())
        val attached = object : ChatClientHolder.Owner {
            override fun handOver() {
                // Fully attached and not cleared: it releases its documents through the holder.
                holder.release {
                    delay(100)
                    order += "old detached"
                }
            }
        }
        holder.takeOver(attached)
        holder.takeOver(FakeOwner("new", order))
        withTimeout(3_000) { holder.awaitReleased() }
        order += "new attaches"

        assertEquals(listOf("old detached", "new attaches"), order)
    }
}
