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

package dev.yorkie.api

import com.google.protobuf.timestamp
import dev.yorkie.api.v1.revisionSummary
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Test

/** Ports JS `revision_converter_test.ts` (yorkie-js-sdk v0.7.32, #1586). */
class RevisionConverterTest {

    @Test
    fun `should carry the server_seq and epoch anchor`() {
        val revision = revisionSummary {
            id = "rev-1"
            label = "v1"
            description = "first"
            snapshot = """{"counter":1}"""
            createdAt = timestamp { seconds = 1_781_222_400 }
            serverSeq = 42
            epoch = 3
        }.toRevisionSummary()

        assertEquals("rev-1", revision.id)
        assertEquals("v1", revision.label)
        assertEquals("first", revision.description)
        assertEquals("""{"counter":1}""", revision.snapshot)
        assertEquals(Date(1_781_222_400_000), revision.createdAt)
        assertEquals(42L, revision.serverSeq)
        assertEquals(3L, revision.epoch)
    }

    @Test
    fun `should keep int64 values beyond the double-safe range exact`() {
        val big = (1L shl 53) + 1
        val revision = revisionSummary {
            serverSeq = big
            epoch = big
        }.toRevisionSummary()

        assertEquals(big, revision.serverSeq)
        assertEquals(big, revision.epoch)
    }

    /** A server older than v0.7.32 does not send the fields. */
    @Test
    fun `should default the anchor to 0 when the server omits it`() {
        val revision = revisionSummary { id = "rev-old" }.toRevisionSummary()

        assertEquals(0L, revision.serverSeq)
        assertEquals(0L, revision.epoch)
    }
}
