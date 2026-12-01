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

package dev.yorkie.example.chat.ui

import dev.yorkie.example.chat.data.ChannelInfo
import dev.yorkie.example.chat.data.ClientRecoveryFailed
import dev.yorkie.example.chat.data.Message
import dev.yorkie.example.chat.data.Reply
import dev.yorkie.example.chat.data.makeUser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatUiStateTest {
    private val general = ChannelInfo("general", "General")
    private val design = ChannelInfo("design", "Design")

    private fun state(
        channels: List<ChannelInfo> = listOf(general, design),
        openId: String = "general",
        messages: List<Message> = emptyList(),
        threadId: String? = null,
    ) = ChatUiState(
        channels = channels,
        me = makeUser(),
        openId = openId,
        channelReady = true,
        messages = messages,
        threadId = threadId,
    )

    private fun message(id: String) = Message(
        Reply(id, "u", "n", "#000", id, ""),
        reactions = emptyMap(),
        replies = emptyList(),
    )

    @Test
    fun test_the_label_is_the_open_channel_even_after_the_list_drops_it() {
        val s = state(channels = listOf(design))
        assertEquals("general (removed)", s.openLabel)
        assertNull(s.openChannel)
        assertEquals("General", state().openLabel)
    }

    @Test
    fun test_the_composer_is_off_for_a_channel_the_list_no_longer_has() {
        assertTrue(state().canWrite)
        assertFalse(state(channels = listOf(design)).canWrite)
        assertFalse(state().copy(channelReady = false).canWrite)
    }

    @Test
    fun test_a_list_update_during_go_offline_moves_the_channel_after_going_online() {
        val removed = listOf(design)
        // Going offline: the list arrives while switching and then while offline; nothing moves.
        assertNull(reconcileFor(removed, switching = true, offline = false))
        assertNull(reconcileFor(removed, switching = false, offline = true))
        // The label stays on the open channel, and writes stay off, for that whole time.
        val offline = state(channels = removed).copy(offline = true)
        assertEquals("general (removed)", offline.openLabel)
        assertFalse(offline.canWrite)
        // Going online while still switching: nothing yet; once the switch clears, it moves.
        assertNull(reconcileFor(removed, switching = true, offline = false))
        assertEquals("design", reconcileFor(removed, switching = false, offline = false))
    }

    @Test
    fun test_a_trimmed_parent_keeps_the_thread_open_with_no_parent() {
        val parent = message("m1")
        val open = state(messages = listOf(parent), threadId = "m1")
        assertNotNull(open.thread)
        val trimmed = open.copy(messages = listOf(message("m2")))
        assertEquals("m1", trimmed.threadId)
        assertNull(trimmed.thread)
    }

    @Test
    fun test_a_failed_recovery_is_not_reported_as_an_unreachable_server() {
        val plain = state().copy(status = ConnectionStatus.Error)
        assertEquals(UNREACHABLE_MESSAGE, plain.connectErrorMessage)
        assertEquals(SWITCH_FAILED_MESSAGE, plain.switchErrorMessage)

        val failed = plain.copy(recoveryFailed = true)
        assertEquals(RECOVERY_FAILED_MESSAGE, failed.connectErrorMessage)
        assertEquals(RECOVERY_SWITCH_FAILED_MESSAGE, failed.switchErrorMessage)
        assertFalse(failed.connectErrorMessage.contains("reach"))
    }

    private fun reconcileFor(
        channels: List<ChannelInfo>,
        switching: Boolean,
        offline: Boolean,
    ) = dev.yorkie.example.chat.data.reconcileTarget(
        channels,
        "general",
        offline = offline,
        switching = switching,
        ready = true,
    )

    @Test
    fun test_a_lost_workspace_after_a_recovery_is_a_connection_error() {
        val s = state().copy(status = ConnectionStatus.Connected, switching = true)
            .afterSwitchFailure(WorkspaceMoveFailed(IllegalStateException()))
        assertEquals(ConnectionStatus.Error, s.status)
        assertFalse(s.switching)
        assertFalse(s.switchFailed)
        assertEquals(RECOVERY_FAILED_MESSAGE, s.connectErrorMessage)
    }

    @Test
    fun test_other_channel_failures_stay_a_failed_switch() {
        val base = state().copy(status = ConnectionStatus.Connected, switching = true)
        val plain = base.afterSwitchFailure(IllegalStateException())
        assertEquals(ConnectionStatus.Connected, plain.status)
        assertTrue(plain.switchFailed)
        assertEquals(SWITCH_FAILED_MESSAGE, plain.switchErrorMessage)
        val recovery = base.afterSwitchFailure(ClientRecoveryFailed(IllegalStateException()))
        assertEquals(ConnectionStatus.Connected, recovery.status)
        assertEquals(RECOVERY_SWITCH_FAILED_MESSAGE, recovery.switchErrorMessage)
    }
}
