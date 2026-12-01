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
import dev.yorkie.document.Document
import dev.yorkie.util.YorkieException
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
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

    // ---- Recovery from an orphan attachment ----------------------------------------------

    private val extras = mutableListOf<Client>()

    private fun spareClient() = Client(options = Client.Options(), host = "0.0.0.0").also {
        extras += it
    }

    private fun refusal() = YorkieException(
        YorkieException.Code.ErrDocumentAlreadyAttached,
        "document is already attached",
    )

    /** What the holder was told to do, to prove that nothing was detached or deactivated. */
    private class Recorder {
        val activated = Collections.synchronizedList(mutableListOf<Client>())
        val retired = Collections.synchronizedList(mutableListOf<Client>())
    }

    private fun recoveringHolder(
        recorder: Recorder,
        activateFails: Boolean = false,
        withFactory: Boolean = true,
    ): ChatClientHolder {
        val factory: (() -> Client)? = if (withFactory) ({ spareClient() }) else null
        return ChatClientHolder(
            client,
            newClient = factory,
            activate = { c ->
                if (activateFails) error("unreachable")
                recorder.activated += c
            },
            retire = { c -> recorder.retired += c },
        )
    }

    @AfterTest
    fun closeSpares() = extras.forEach { it.close() }

    @Test
    fun test_a_refused_attach_is_retried_once_on_a_new_activated_client() = runBlocking {
        val recorder = Recorder()
        val subject = recoveringHolder(recorder)
        val seen = mutableListOf<Client>()

        subject.attachWithRecovery { on ->
            seen += on
            if (seen.size == 1) throw refusal()
        }

        assertEquals(2, seen.size)
        assertSame(client, seen[0])
        assertNotSame(client, seen[1])
        assertSame(subject.client, seen[1], "the holder now hands out the new client")
        assertEquals(listOf(seen[1]), recorder.activated)
        // The old client is only stopped locally.
        assertEquals(listOf(client), recorder.retired)
    }

    @Test
    fun test_the_new_client_is_in_place_before_the_other_documents_move() = runBlocking {
        val subject = recoveringHolder(Recorder())
        var movedOn: Client? = null

        subject.attachWithRecovery(onNewClient = { movedOn = subject.client }) { on ->
            if (on === client) throw refusal()
        }

        assertNotSame(client, movedOn)
    }

    @Test
    fun test_other_errors_are_not_recovered() = runBlocking {
        val recorder = Recorder()
        val subject = recoveringHolder(recorder)

        val other = YorkieException(YorkieException.Code.ErrAlreadyAttached, "x")
        val thrown = assertFailsWith<YorkieException> {
            subject.attachWithRecovery { throw other }
        }

        assertSame(other, thrown)
        assertSame(client, subject.client)
        assertEquals(emptyList(), recorder.retired)
    }

    @Test
    fun test_a_second_refusal_on_the_new_client_is_thrown_not_looped() = runBlocking {
        val subject = recoveringHolder(Recorder())
        var attempts = 0

        val failure = assertFailsWith<ClientRecoveryFailed> {
            subject.attachWithRecovery {
                attempts++
                throw refusal()
            }
        }

        assertEquals(2, attempts)
        assertEquals(
            YorkieException.Code.ErrDocumentAlreadyAttached,
            (failure.cause as YorkieException).code,
        )
    }

    @Test
    fun test_a_client_that_cannot_be_activated_keeps_the_old_one_and_fails_clearly() = runBlocking {
        val recorder = Recorder()
        val subject = recoveringHolder(recorder, activateFails = true)

        val failure = assertFailsWith<ClientRecoveryFailed> {
            subject.attachWithRecovery { throw refusal() }
        }

        assertEquals(
            YorkieException.Code.ErrDocumentAlreadyAttached,
            (failure.cause as YorkieException).code,
        )
        assertSame(client, subject.client)
        // Only the half-made new client was dropped; the old one is not touched.
        assertEquals(1, recorder.retired.size)
        assertNotSame(client, recorder.retired.single())
    }

    @Test
    fun test_without_a_way_to_make_a_client_the_recovery_fails() = runBlocking {
        val subject = recoveringHolder(Recorder(), withFactory = false)

        assertFailsWith<ClientRecoveryFailed> {
            subject.attachWithRecovery { throw refusal() }
        }
        Unit
    }

    @Test
    fun test_a_recovery_that_is_not_allowed_throws_the_refusal() = runBlocking {
        val subject = recoveringHolder(Recorder())

        val thrown = assertFailsWith<YorkieException> {
            subject.attachWithRecovery(canRecover = { false }) { throw refusal() }
        }

        assertEquals(YorkieException.Code.ErrDocumentAlreadyAttached, thrown.code)
        assertSame(client, subject.client)
    }

    @Test
    fun test_two_callers_that_fail_together_make_one_new_client() = runBlocking {
        val recorder = Recorder()
        val subject = recoveringHolder(recorder)

        val results = listOf(
            async(Dispatchers.Default) { subject.replaceClient(client) },
            async(Dispatchers.Default) { subject.replaceClient(client) },
        ).map { it.await() }

        assertEquals(listOf(true, true), results)
        assertEquals(1, recorder.activated.size)
        assertEquals(listOf(client), recorder.retired)
    }

    @Test
    fun test_a_document_of_the_old_client_is_orphaned_after_the_swap() = runBlocking {
        val subject = recoveringHolder(Recorder())
        val onOld = Document("on-old")
        val unbound = Document("unbound")
        subject.bind(onOld, client)
        assertFalse(subject.isOrphaned(onOld))

        assertTrue(subject.replaceClient(client))

        assertTrue(subject.isOrphaned(onOld))
        assertFalse(subject.isOrphaned(unbound), "a document never attached is not orphaned")
        val onNew = Document("on-new")
        subject.bind(onNew, subject.client)
        assertFalse(subject.isOrphaned(onNew))
    }

    @Test
    fun test_a_retained_orphan_is_only_closed_when_its_key_is_settled() = runBlocking {
        val subject = recoveringHolder(Recorder())
        val doc = Document("retained-orphan")
        subject.bind(doc, client)
        subject.retain(doc)
        assertTrue(subject.replaceClient(client))

        assertTrue(subject.settle("retained-orphan") { error("no detach for an orphan") })
        assertFalse(subject.isRetained("retained-orphan"))
    }
}
