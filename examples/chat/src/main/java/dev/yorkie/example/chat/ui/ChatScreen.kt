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

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Divider
import androidx.compose.material.DrawerValue
import androidx.compose.material.DropdownMenu
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.MaterialTheme
import androidx.compose.material.ModalDrawer
import androidx.compose.material.OutlinedButton
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.material.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.yorkie.example.chat.data.ChatPresence
import dev.yorkie.example.chat.data.EMOJIS
import dev.yorkie.example.chat.data.Message
import dev.yorkie.example.chat.data.Reply
import dev.yorkie.example.chat.data.parseTime
import dev.yorkie.example.chat.ui.theme.Danger
import dev.yorkie.example.chat.ui.theme.Gray100
import dev.yorkie.example.chat.ui.theme.Gray200
import dev.yorkie.example.chat.ui.theme.Gray300
import dev.yorkie.example.chat.ui.theme.Gray500
import dev.yorkie.example.chat.ui.theme.Gray700
import dev.yorkie.example.chat.ui.theme.Gray900
import dev.yorkie.example.chat.ui.theme.Orange
import dev.yorkie.example.chat.ui.theme.Success
import dev.yorkie.example.chat.ui.theme.peerColor
import java.text.SimpleDateFormat
import java.util.Locale
import kotlinx.coroutines.launch

private const val MAX_LINES = 6

/** A button under a state message. */
private data class ScreenAction(val label: String, val onClick: () -> Unit)

/** The whole app: a message column, the channel rail in a drawer and a thread over the column. */
@Composable
fun ChatScreen(viewModel: ChatViewModel) {
    val state by viewModel.state.collectAsState()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    when (state.status) {
        ConnectionStatus.Error -> StateMessage(
            state.connectErrorMessage,
            action = ScreenAction("Try again", viewModel::retryConnect),
        )

        ConnectionStatus.Connecting -> StateMessage("Joining the workspace…")
        else -> ModalDrawer(
            drawerState = drawerState,
            gesturesEnabled = drawerState.isOpen,
            drawerContent = {
                ChannelRail(
                    state = state,
                    onOpen = { id ->
                        viewModel.selectChannel(id)
                        scope.launch { drawerState.close() }
                    },
                )
            },
        ) {
            ChatBody(
                state = state,
                viewModel = viewModel,
                onShowChannels = { scope.launch { drawerState.open() } },
            )
        }
    }
}

@Composable
private fun StateMessage(text: String, action: ScreenAction? = null) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text, color = Gray700)
            if (action != null) {
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = action.onClick,
                    colors = ButtonDefaults.buttonColors(backgroundColor = Orange),
                ) { Text(action.label, color = Color.White) }
            }
        }
    }
}

@Composable
private fun ChatBody(
    state: ChatUiState,
    viewModel: ChatViewModel,
    onShowChannels: () -> Unit,
) {
    val here = state.people.filter { it.channelId == state.openId }
    val typers = here.filter { it.typing && it.userId != state.me.userId }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().imePadding().navigationBarsPadding()) {
            Header(state, here.size, viewModel, onShowChannels)
            Divider(color = Gray300)
            MessageList(
                messages = state.messages,
                me = state.me,
                pendingIds = state.pendingIds,
                onReact = viewModel::react,
                onOpenThread = viewModel::openThread,
                modifier = Modifier.weight(1f),
            )
            TypingLine(typers.map { it.name })
            Composer(
                placeholder = "Message #${state.openLabel}",
                enabled = state.canWrite,
                onDraftChanged = viewModel::onDraftChanged,
                onBlur = viewModel::onComposerBlur,
                onSend = viewModel::send,
            )
        }
        if (state.threadId != null) {
            // Stays open when the parent was trimmed, so the draft and the error remain visible.
            ThreadSheet(
                message = state.thread,
                canReply = state.canWrite && state.thread != null,
                me = state.me,
                pendingIds = state.pendingIds,
                onClose = { viewModel.openThread(null) },
                onSendReply = { text -> viewModel.sendReply(state.threadId, text) },
                onDraftChanged = viewModel::onDraftChanged,
                onBlur = viewModel::onComposerBlur,
            )
        }
    }
}

@Composable
private fun Header(
    state: ChatUiState,
    hereCount: Int,
    viewModel: ChatViewModel,
    onShowChannels: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onShowChannels) { Text("☰", fontSize = 20.sp, color = Gray900) }
        Column(Modifier.weight(1f)) {
            Text("# ${state.openLabel}", fontWeight = FontWeight.SemiBold, color = Gray900)
            Text(
                "$hereCount here now",
                fontSize = 12.sp,
                color = Gray700,
            )
        }
        val (label, dot) = when (state.status) {
            ConnectionStatus.Connected -> "Connected" to Success
            ConnectionStatus.Offline -> "Offline" to Gray500
            else -> "Connecting" to Gray500
        }
        Dot(dot, 8.dp)
        Text(
            label,
            fontSize = 12.sp,
            color = Gray700,
            modifier = Modifier.padding(start = 4.dp, end = 8.dp),
        )
        OutlinedButton(
            onClick = viewModel::toggleOffline,
            enabled = !state.switching && state.channelReady,
            border = BorderStroke(1.dp, Gray300),
        ) { Text(if (state.offline) "Go online" else "Go offline", fontSize = 12.sp) }
    }
    if (state.switchFailed) {
        Text(
            state.switchErrorMessage,
            color = Danger,
            fontSize = 12.sp,
            modifier = Modifier.clickable(onClick = viewModel::retryChannel)
                .padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
    if (state.toggleFailed) {
        // Not clickable: the button above tries again (the JS example shows a plain line too).
        Text(
            TOGGLE_FAILED_MESSAGE,
            color = Danger,
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun Dot(color: Color, size: androidx.compose.ui.unit.Dp) {
    Box(Modifier.size(size).clip(CircleShape).background(color))
}

@Composable
private fun Avatar(name: String, color: String) {
    Box(
        Modifier.size(32.dp).clip(RoundedCornerShape(4.dp)).background(peerColor(color)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            name.firstOrNull()?.uppercase().orEmpty(),
            color = Color.White,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun ChannelRail(state: ChatUiState, onOpen: (String) -> Unit) {
    val enabled = !state.switching && (state.channelReady || state.switchFailed) &&
        !state.offline
    Column(Modifier.fillMaxHeight().background(Gray100).padding(vertical = 16.dp)) {
        Text(
            "Yorkie Chat",
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        state.channels.forEach { channel ->
            val open = channel.id == state.openId
            Row(
                Modifier.fillMaxWidth()
                    .clickable(enabled = enabled) { onOpen(channel.id) }
                    .padding(end = 16.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.width(2.dp).height(20.dp)
                        .background(if (open) Orange else Color.Transparent),
                )
                Text(
                    "# ${channel.name}",
                    modifier = Modifier.weight(1f).padding(start = 14.dp),
                    fontWeight = if (open) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (enabled || open) Gray900 else Gray500,
                )
                state.people.filter { it.channelId == channel.id }.forEach {
                    Dot(peerColor(it.color), 8.dp)
                    Spacer(Modifier.width(3.dp))
                }
            }
        }
        Text(
            "ONLINE",
            fontSize = 11.sp,
            color = Gray700,
            modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 6.dp),
        )
        if (state.people.size <= 1) {
            Text(
                "You're alone here. Open the chat on another device or in the JS example.",
                fontSize = 12.sp,
                color = Gray700,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
        state.people.sortedBy { it.joinedAt }.forEach { p ->
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Dot(peerColor(p.color), 8.dp)
                Text(
                    if (p.userId == state.me.userId) "${p.name} (you)" else p.name,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
    }
}

private fun typingLine(names: List<String>) = when (names.size) {
    0 -> ""
    1 -> "${names[0]} is typing…"
    2 -> "${names[0]} and ${names[1]} are typing…"
    else -> "Several people are typing…"
}

@Composable
private fun TypingLine(names: List<String>) {
    Text(
        typingLine(names),
        fontSize = 12.sp,
        color = Gray700,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(18.dp),
    )
}

private fun displayTime(at: String): String {
    val date = parseTime(at) ?: return ""
    return SimpleDateFormat("HH:mm", Locale.getDefault()).format(date)
}

@Composable
private fun MessageList(
    messages: List<Message>,
    me: ChatPresence,
    pendingIds: Set<String>,
    onReact: (String, String) -> Unit,
    onOpenThread: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }
    LazyColumn(modifier.fillMaxWidth(), state = listState) {
        items(messages, key = { it.id }) { m ->
            MessageRow(m, me, m.id in pendingIds, onReact, onOpenThread)
        }
    }
}

@Composable
private fun AuthorLine(reply: Reply, pending: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(reply.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        Text(
            displayTime(reply.at),
            fontSize = 12.sp,
            color = Gray700,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
    Text(reply.text, fontSize = 14.sp, color = Gray900)
    if (pending) Text("Not sent yet", fontSize = 12.sp, color = Gray700)
}

@Composable
private fun MessageRow(
    m: Message,
    me: ChatPresence,
    pending: Boolean,
    onReact: (String, String) -> Unit,
    onOpenThread: (String) -> Unit,
) {
    var picker by rememberSaveable(m.id) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Avatar(m.reply.name, m.reply.color)
        Column(Modifier.padding(start = 10.dp).weight(1f)) {
            AuthorLine(m.reply, pending)
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                m.reactions.filterValues { it.isNotEmpty() }.forEach { (emoji, people) ->
                    val mine = me.userId in people
                    Row(
                        Modifier.padding(end = 6.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .border(
                                1.dp,
                                if (mine) Orange else Gray300,
                                RoundedCornerShape(4.dp),
                            )
                            .background(if (mine) Orange.copy(alpha = 0.12f) else Color.Transparent)
                            .clickable { onReact(m.id, emoji) }
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(emoji, fontSize = 13.sp)
                        Text(
                            "${people.size}",
                            fontSize = 12.sp,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
                Box {
                    Text(
                        "☺+",
                        color = Gray700,
                        modifier = Modifier.clip(RoundedCornerShape(4.dp))
                            .clickable { picker = true }.padding(
                                horizontal = 6.dp,
                                vertical = 2.dp,
                            ),
                    )
                    DropdownMenu(expanded = picker, onDismissRequest = { picker = false }) {
                        Row {
                            EMOJIS.forEach { emoji ->
                                DropdownMenuItem(
                                    onClick = {
                                        picker = false
                                        onReact(m.id, emoji)
                                    },
                                    modifier = Modifier.width(48.dp),
                                ) { Text(emoji) }
                            }
                        }
                    }
                }
                Text(
                    if (m.replies.isEmpty()) "Reply" else "${m.replies.size} replies",
                    color = Orange,
                    fontSize = 12.sp,
                    modifier = Modifier.clickable { onOpenThread(m.id) }.padding(6.dp),
                )
            }
        }
    }
}

@Composable
private fun Composer(
    placeholder: String,
    enabled: Boolean,
    onDraftChanged: (String) -> Unit,
    onBlur: () -> Unit,
    onSend: suspend (String) -> Boolean,
    readOnlyWhenDisabled: Boolean = false,
) {
    var text by rememberSaveable { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    if (failed) {
        Text(
            "Couldn't send. Your message is still here.",
            color = Danger,
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
    }
    Row(
        Modifier.fillMaxWidth().padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = {
                text = it
                failed = false
                onDraftChanged(it)
            },
            // A draft that cannot be sent any more stays selectable, so it can be copied out.
            enabled = (enabled || readOnlyWhenDisabled) && !sending,
            readOnly = !enabled && readOnlyWhenDisabled,
            placeholder = { Text(placeholder) },
            maxLines = MAX_LINES,
            modifier = Modifier.weight(1f).onFocusChanged { if (!it.isFocused) onBlur() },
        )
        Button(
            enabled = enabled && !sending && text.isNotBlank(),
            colors = ButtonDefaults.buttonColors(backgroundColor = Orange),
            onClick = {
                val submitted = text
                sending = true
                failed = false
                scope.launch {
                    try {
                        // The draft stays until the local write succeeded.
                        if (onSend(submitted)) {
                            if (text == submitted) text = ""
                        } else {
                            failed = true
                        }
                    } finally {
                        sending = false
                    }
                }
            },
        ) { Text("Send", color = Color.White) }
    }
}

/** A thread over the message column: the parent message on top and a reply box. */
@Composable
private fun ThreadSheet(
    message: Message?,
    canReply: Boolean,
    me: ChatPresence,
    pendingIds: Set<String>,
    onClose: () -> Unit,
    onSendReply: suspend (String) -> Boolean,
    onDraftChanged: (String) -> Unit,
    onBlur: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colors.background).imePadding()
            .navigationBarsPadding(),
    ) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onClose) { Text("← Back", color = Gray900) }
            Text("Thread", fontWeight = FontWeight.SemiBold)
        }
        Divider(color = Gray300)
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (message == null) {
                item {
                    Text(
                        "This message is no longer available. A reply you were writing stays " +
                            "below so you can copy it.",
                        color = Danger,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                return@LazyColumn
            }
            item {
                Row(Modifier.padding(16.dp).background(Gray200).padding(8.dp)) {
                    Avatar(message.reply.name, message.reply.color)
                    Column(Modifier.padding(start = 10.dp)) {
                        AuthorLine(message.reply, message.id in pendingIds)
                    }
                }
            }
            items(message.replies, key = { it.id }) { r ->
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Avatar(r.name, r.color)
                    Column(Modifier.padding(start = 10.dp)) {
                        AuthorLine(r, r.id in pendingIds)
                    }
                }
            }
        }
        Composer(
            placeholder = "Reply as ${me.name}",
            enabled = canReply,
            readOnlyWhenDisabled = true,
            onDraftChanged = onDraftChanged,
            onBlur = onBlur,
            onSend = onSendReply,
        )
    }
}
