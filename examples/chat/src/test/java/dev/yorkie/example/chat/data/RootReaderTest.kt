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
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** The off-main root read and the order in which its results may be applied. */
class RootReaderTest {

    @Test
    fun test_a_newer_read_is_not_overwritten_by_an_older_slower_one() {
        val reads = ReadSequence()
        val older = reads.begin()
        val newer = reads.begin()

        assertTrue(reads.accept(newer))
        assertFalse(reads.accept(older), "the older read finished last and must be dropped")
    }

    @Test
    fun test_reads_that_finish_in_order_are_all_applied() {
        val reads = ReadSequence()
        val first = reads.begin()
        assertTrue(reads.accept(first))
        val second = reads.begin()
        assertTrue(reads.accept(second))
        assertFalse(reads.accept(second), "a result is applied once")
    }

    @Test
    fun test_the_read_runs_off_the_calling_thread() = runBlocking {
        val caller = Thread.currentThread()
        var readThread: Thread? = null

        val value = readOffMain {
            readThread = Thread.currentThread()
            42
        }

        assertEquals(42, value)
        assertNotEquals(caller, readThread, "the read must not run on the caller's thread")
        assertTrue(readThread?.name.orEmpty().startsWith("DefaultDispatcher"))
    }

    @Test
    fun test_overlapping_reads_apply_the_newest_whatever_the_finishing_order() = runBlocking {
        val reads = ReadSequence()
        val release = CompletableDeferred<Unit>()
        var shown: String? = null

        // The first read starts and is slow; the second starts later and finishes at once.
        val firstSeq = reads.begin()
        val first = launch {
            val result = readOffMain {
                release.await()
                "old"
            }
            withContext(Dispatchers.Unconfined) { if (reads.accept(firstSeq)) shown = result }
        }
        val seq = reads.begin()
        val newest = readOffMain { "new" }
        if (reads.accept(seq)) shown = newest
        release.complete(Unit)
        first.join()

        assertEquals("new", shown)
    }

    @Test
    fun test_a_large_root_is_parsed_off_main_and_read_in_full() = runBlocking {
        val big = JsonArray(List(20_000) { JsonPrimitive(it) })
        val size = readOffMain { parseRoot("{\"messages\":$big}")?.get("messages") }

        assertEquals(big, size)
    }
}
