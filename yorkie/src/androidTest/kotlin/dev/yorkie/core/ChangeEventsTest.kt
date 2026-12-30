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

package dev.yorkie.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.yorkie.assertJsonContentEquals
import dev.yorkie.core.Client.SyncMode.Manual
import dev.yorkie.document.Document
import dev.yorkie.document.change.ChangeEventInput
import dev.yorkie.document.change.UpdateOptions
import java.util.UUID
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Change events against a server that advertises the `change-events` capability (v0.7.33). The
 * delivery itself (JS `change_events_test.ts`) is not covered: the server cannot reach a webhook
 * on the device.
 */
@RunWith(AndroidJUnit4::class)
class ChangeEventsTest {
    private val key = UUID.randomUUID().toString().toDocKey()
    private val clients = List(2) { createClient() }
    private val documents = List(2) { Document(key) }

    @After
    fun tearDown() {
        runBlocking {
            clients.zip(documents).forEach { (client, document) ->
                // A failed detach must not skip the rest of the cleanup.
                runCatching { client.detachDocument(document).await() }
                runCatching { client.deactivateAsync().await() }
                document.close()
                client.close()
            }
        }
    }

    @Test
    fun a_change_with_events_is_accepted_and_reaches_a_peer() {
        runBlocking {
            clients.zip(documents).forEach { (client, document) ->
                client.activateAsync().await().getOrThrow()
                client.attachDocument(document, syncMode = Manual).await().getOrThrow()
                assertTrue(document.supportsChangeEvents())
            }

            documents[0].updateAsync(
                UpdateOptions(
                    message = "mention",
                    events = listOf(
                        ChangeEventInput("comment.mention", mapOf("threadId" to "t1")),
                        ChangeEventInput("thread.resolved", null),
                    ),
                ),
            ) { root, _ -> root["k"] = "v" }.await().getOrThrow()
            clients[0].syncAsync().await().getOrThrow()
            clients[1].syncAsync().await().getOrThrow()

            assertJsonContentEquals("""{"k":"v"}""", documents[1].toJson())
        }
    }
}
