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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.yorkie.core.Client
import dev.yorkie.core.ResourceStatus
import dev.yorkie.document.Document
import dev.yorkie.example.chat.data.AttachGate
import dev.yorkie.example.chat.data.ChannelInfo
import dev.yorkie.example.chat.data.ChatClientHolder
import dev.yorkie.example.chat.data.ChatPresence
import dev.yorkie.example.chat.data.ClientRecoveryFailed
import dev.yorkie.example.chat.data.DEFAULT_CHANNELS
import dev.yorkie.example.chat.data.EMOJIS
import dev.yorkie.example.chat.data.Message
import dev.yorkie.example.chat.data.ReadSequence
import dev.yorkie.example.chat.data.Reply
import dev.yorkie.example.chat.data.addMessage
import dev.yorkie.example.chat.data.addReply
import dev.yorkie.example.chat.data.channelInitialRoot
import dev.yorkie.example.chat.data.channelKey
import dev.yorkie.example.chat.data.clashInput
import dev.yorkie.example.chat.data.cleanText
import dev.yorkie.example.chat.data.initialChannelId
import dev.yorkie.example.chat.data.isoTime
import dev.yorkie.example.chat.data.makeUser
import dev.yorkie.example.chat.data.newId
import dev.yorkie.example.chat.data.nextIdentity
import dev.yorkie.example.chat.data.openChannelLabel
import dev.yorkie.example.chat.data.parseRoot
import dev.yorkie.example.chat.data.presenceMapOf
import dev.yorkie.example.chat.data.readChannels
import dev.yorkie.example.chat.data.readMessages
import dev.yorkie.example.chat.data.readOffMain
import dev.yorkie.example.chat.data.readPeople
import dev.yorkie.example.chat.data.readPresence
import dev.yorkie.example.chat.data.reconcileTarget
import dev.yorkie.example.chat.data.toggleReaction
import dev.yorkie.example.chat.data.workspaceInitialRoot
import dev.yorkie.util.YorkieException
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import timber.log.Timber

enum class ConnectionStatus { Connecting, Connected, Offline, Error }

const val UNREACHABLE_MESSAGE =
    "Couldn't reach the Yorkie server. Check that it's running, then try again."
const val RECOVERY_FAILED_MESSAGE =
    "The server still holds an earlier connection of this app and a new connection could not " +
        "be made. Check that the server is running, then try again."
const val SWITCH_FAILED_MESSAGE = "Couldn't switch. Tap to try again."
const val TOGGLE_FAILED_MESSAGE = "Couldn't change the connection. Try again."
const val RECOVERY_SWITCH_FAILED_MESSAGE =
    "Couldn't open the channel on a new connection. Tap to try again."

/**
 * The workspace document could not be attached again on the new client after a recovery (see
 * `moveWorkspaceIfOrphaned`). The screen then has no workspace, so it is a connection error, not
 * a failed channel switch.
 */
class WorkspaceMoveFailed(cause: Throwable) :
    Exception("Could not move the workspace to the new client", cause)

/**
 * The state after opening a channel failed with [e]. A lost workspace ([WorkspaceMoveFailed])
 * goes to the error screen, whose "Try again" attaches the workspace and the channel again; any
 * other failure is a failed switch that is retried by choosing a channel.
 */
fun ChatUiState.afterSwitchFailure(e: Throwable): ChatUiState = when (e) {
    is WorkspaceMoveFailed -> copy(
        status = ConnectionStatus.Error,
        switching = false,
        switchFailed = false,
        recoveryFailed = true,
    )

    else -> copy(
        switching = false,
        switchFailed = true,
        recoveryFailed = e is ClientRecoveryFailed,
    )
}

data class ChatUiState(
    val status: ConnectionStatus = ConnectionStatus.Connecting,
    val channels: List<ChannelInfo> = DEFAULT_CHANNELS,
    val people: List<ChatPresence> = emptyList(),
    val me: ChatPresence,
    val openId: String,
    val channelReady: Boolean = false,
    val messages: List<Message> = emptyList(),
    val offline: Boolean = false,
    val switching: Boolean = false,
    val switchFailed: Boolean = false,
    /** Going offline or online failed; retried with the same button, not by reopening a channel. */
    val toggleFailed: Boolean = false,
    /** The last failure was an orphan attachment that a new client could not get out of. */
    val recoveryFailed: Boolean = false,
    val pendingIds: Set<String> = emptySet(),
    val threadId: String? = null,
) {
    val loading get() = status == ConnectionStatus.Connecting

    /** What the error screen says: a failed recovery is not "server unreachable". */
    val connectErrorMessage
        get() = if (recoveryFailed) RECOVERY_FAILED_MESSAGE else UNREACHABLE_MESSAGE

    /** What the failed-switch line says. */
    val switchErrorMessage
        get() = if (recoveryFailed) RECOVERY_SWITCH_FAILED_MESSAGE else SWITCH_FAILED_MESSAGE

    /** The open channel as listed now; null while the stored list has dropped it. */
    val openChannel get() = channels.find { it.id == openId }

    /** What the header shows: always the channel that is open, never a fallback. */
    val openLabel get() = openChannelLabel(channels, openId)

    /** The composer writes to the open channel, so it is off when that channel is not listed. */
    val canWrite get() = channelReady && openChannel != null

    /** The thread's parent, or null when no thread is open or the parent was trimmed. */
    val thread get() = messages.find { it.id == threadId }
}

/**
 * The chat example's logic. One workspace document (`<prefix>`) stays attached for the whole
 * session: its root is the channel list and its presence is who is in which channel and who is
 * typing. Each channel is its own document (`<prefix>-<channelId>`), attached while it is open.
 * This mirrors yorkie-js-sdk `examples/react-chat/src/App.tsx`.
 */
class ChatViewModel(
    private val prefix: String,
    private val clientHolder: ChatClientHolder,
) : ViewModel(), ChatClientHolder.Owner {

    private val initialUser = makeUser()
    private val _state = MutableStateFlow(
        ChatUiState(me = initialUser, openId = initialUser.channelId),
    )
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private val client: Client get() = clientHolder.client
    private var workspace = Document(prefix)
    private val workspaceJobs = mutableListOf<Job>()
    private var channelDoc: Document? = null
    private var channelJob: Job? = null
    private var typingIdle: Job? = null

    // Read from several coroutines: written on the main thread, so plain fields are enough.
    private var typing = false
    private var offlineFlag = false
    private var cleared = false
    private var workspaceGate = AttachGate()

    /** The name and color last read from our own presence, or published and not read back yet. */
    private var identity = initialUser.name to initialUser.color
    private var lastPut: Pair<String, String>? = null
    private var channelGate = AttachGate()

    private suspend fun connect() {
        try {
            if (!attachWorkspace(initialUser)) return
            lastPut = null // a new attach: nothing published before it is pending
            _state.update { it.copy(status = ConnectionStatus.Connected) }
            refreshWorkspace()
            // Clashes are not resolved while connecting; decide once now that we are ready, even
            // if no further presence event arrives (or the root could not be read above).
            onPresences()
            // The channel list is loaded: open `general` when it is listed, else the first listed
            // channel, so the header and the writes agree (JS shows `channels[0]` then too). The
            // presence then says the same.
            val first = initialChannelId(_state.value.channels, initialUser.channelId)
            openChannel(first, announce = first != initialUser.channelId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("Could not join the workspace: %s", e::class.java.simpleName)
            // Not attached: nothing to detach, so the document can be closed.
            if (workspace.getStatus() != ResourceStatus.Attached) workspace.close()
            _state.update {
                it.copy(
                    status = ConnectionStatus.Error,
                    recoveryFailed = e is ClientRecoveryFailed,
                )
            }
        }
    }

    /**
     * Attaches [workspace] with [presence] as its initial presence, collecting its events from
     * before the attach. Returns false when the screen was cleared meanwhile (the attach, if it
     * ran, has released its own document) and throws what the attach failed with. [except] is the
     * caller's own attach registration, which must not be waited for. A refusal with
     * `ErrDocumentAlreadyAttached` is recovered on a new client once, unless [recover] is false.
     */
    private suspend fun attachWorkspace(
        presence: ChatPresence,
        except: Job? = null,
        recover: Boolean = true,
    ): Boolean {
        // Collect before the attach so no event is missed.
        workspaceJobs.forEach(Job::cancel)
        workspaceJobs.clear()
        val doc = workspace
        // Captured: a reclaim may replace the fields while an attach below is still running.
        val gate = workspaceGate
        workspaceJobs += viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            doc.presences.collect { guarded("presence") { onPresences() } }
        }
        workspaceJobs += viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            doc.events.collect { guarded("workspace event") { onWorkspaceEvent(it) } }
        }
        clientHolder.ensureActive()
        // A screen that was left a moment ago may still be detaching these keys.
        awaitReleases(except)
        if (cleared) return false
        // A failed detach of this key is retried; the key is not free until it works.
        check(clientHolder.settle(prefix, ::detach)) { "the workspace is still attached" }
        var failure: Exception? = null
        // The attach cannot be cancelled, and when the screen is cleared meanwhile this
        // coroutine is cancelled too, so what follows the attach runs inside the same block:
        // after it returns, the cancellation would throw before anything could release.
        withContext(NonCancellable) {
            val tracking = clientHolder.trackAttach()
            gate.begin()
            try {
                clientHolder.attachWithRecovery(
                    canRecover = { recover && !cleared },
                    onNewClient = { moveWorkspaceIfOrphaned(tracking) },
                ) { on ->
                    attachWithRetry(tracking) {
                        clientHolder.bind(doc, on)
                        on.attachDocument(
                            document = doc,
                            initialPresence = presenceMapOf(presence),
                            initialRoot = workspaceInitialRoot(),
                        ).await().getOrThrow()
                    }
                }
            } catch (e: Exception) {
                failure = e
            } finally {
                // Attached: detach it. Failed: it never attached, so it is only closed.
                if (gate.end()) release(doc)
                tracking.complete()
            }
        }
        if (cleared) return false
        failure?.let { throw it }
        return true
    }

    /**
     * After the client was replaced: the workspace document, if it is attached on the old client,
     * is dropped without any call to the server (see [ChatClientHolder.isOrphaned]) and attached
     * again on the new client, with the presence this client has now. Its subscribers move with
     * it. Not recovered again when this fails: a fresh client has no orphan attachment. A failure
     * is thrown as [WorkspaceMoveFailed]: the old workspace is already closed, so the caller must
     * show the connection error, whose "Try again" attaches the workspace again.
     */
    private suspend fun moveWorkspaceIfOrphaned(own: Job) {
        val old = workspace
        if (old.getStatus() != ResourceStatus.Attached || !clientHolder.isOrphaned(old)) return
        workspaceJobs.forEach(Job::cancel)
        workspaceJobs.clear()
        // The open channel, not `me`: the put that announced it may not be read back yet.
        val presence = _state.value.let { it.me.copy(channelId = it.openId, typing = false) }
        old.close() // local only: the old client is stopped
        workspace = Document(prefix)
        workspaceGate = AttachGate()
        lastPut = null
        try {
            if (attachWorkspace(presence, except = own, recover = false)) refreshWorkspace()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw WorkspaceMoveFailed(e)
        }
    }

    /**
     * Runs [attach]. When it fails with `ErrAlreadyAttached` (an attach or release of this key by
     * an earlier screen is still finishing), waits for those once more and tries once more.
     * [own] is this attach's registration with the holder, which must not be waited for.
     */
    private suspend fun attachWithRetry(own: Job, attach: suspend () -> Unit) {
        try {
            attach()
        } catch (e: YorkieException) {
            if (cleared || e.code != YorkieException.Code.ErrAlreadyAttached) throw e
            Timber.w("Attach found the key still attached; waiting and trying once more")
            awaitReleases(own)
            attach()
        }
    }

    /**
     * Tries again after the connection failed (the error screen's button).
     */
    fun retryConnect() {
        if (_state.value.status != ConnectionStatus.Error || cleared) return
        _state.update { it.copy(status = ConnectionStatus.Connecting, recoveryFailed = false) }
        viewModelScope.launch {
            // Release the failed attempt's document first: it may still be attached (the failure
            // can come after the attach), and a closed or attached one cannot be attached again.
            release(workspace)
            awaitReleases()
            if (cleared) return@launch
            workspace = Document(prefix)
            connect()
        }
    }

    /**
     * Runs [block] and logs, without content, what it throws: a document another client wrote
     * must never crash the process or end the collector that reads it.
     */
    private suspend fun guarded(what: String, block: suspend () -> Unit) {
        // A screen that has been handed over or cleared no longer owns its documents.
        if (cleared) return
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("Could not handle %s: %s", what, e::class.java.simpleName)
        }
    }

    // ---- Reading ---------------------------------------------------------------------------

    private val workspaceReads = ReadSequence()
    private val channelReads = ReadSequence()

    /**
     * Reads [doc]'s root and extracts [extract] from it on `Dispatchers.Default`, since the
     * stringify and the parse grow with what peers wrote and must not block the main thread.
     * Null when the JSON cannot be read (the caller keeps what it has).
     */
    private suspend fun <T> readRoot(doc: Document, extract: (JsonObject) -> T): T? {
        val result = readOffMain {
            parseRoot(doc.getRoot().toJson())?.let(extract)
        }
        if (result == null) Timber.w("Could not read the JSON of document %s", doc.getKey())
        return result
    }

    private suspend fun refreshWorkspace() {
        val doc = workspace
        val seq = workspaceReads.begin()
        val channels = readRoot(doc) { readChannels(it["channels"]) } ?: return
        // Back on the main thread: a newer read may have been applied, or the screen moved on.
        if (cleared || doc !== workspace || !workspaceReads.accept(seq)) return
        _state.update { it.copy(channels = channels) }
        onPresences()
        reconcileOpenChannel()
    }

    /**
     * A stored list without the open channel moves to the first one, as JS does. Skipped while a
     * switch is under way, offline, or before a channel is ready, so it is also called when a
     * switch or a reconnect ends: a list that arrived meanwhile has not been looked at yet.
     */
    private fun reconcileOpenChannel() {
        val s = _state.value
        val target = reconcileTarget(s.channels, s.openId, s.offline, s.switching, s.channelReady)
        if (target != null) selectChannel(target)
    }

    private suspend fun refreshChannel(doc: Document) {
        val seq = channelReads.begin()
        val messages = readRoot(doc) { readMessages(it["messages"]) } ?: return
        if (channelDoc === doc && channelReads.accept(seq)) {
            _state.update { it.copy(messages = messages) }
        }
    }

    private suspend fun onWorkspaceEvent(event: Document.Event) {
        when (event) {
            is Document.Event.RemoteChange, is Document.Event.Snapshot -> refreshWorkspace()
            else -> Unit
        }
    }

    private fun onPresences() {
        val s = _state.value
        val ids = s.channels.map { it.id }.toSet()
        val all = workspace.presences.value
        // Self is the entry under this document's own actor id. A peer cannot take it over by
        // publishing our userId. Only the others are deduplicated by userId, and one that claims
        // our userId is dropped.
        val actor = workspace.changeID.actor
        val self = all[actor]?.let { readPresence(it, ids) }
        val others = readPeople(all.filterKeys { it != actor }.values, ids)
            .filter { it.userId != initialUser.userId }
        if (self != null) {
            identity = self.name to self.color
            if (lastPut == identity) lastPut = null
        }
        // This client is always in its own list, as in JS, even when the presence map has not
        // caught up (it is empty before the attach and when the watch ends). The stand-in carries
        // the name and color last read or published, so what is drawn and what a message is
        // authored with match the wire.
        val published = initialUser.copy(
            name = identity.first,
            color = identity.second,
            channelId = s.openId,
            typing = typing,
        )
        val me = self ?: published
        _state.update { it.copy(people = others + me, me = me) }
        resolveClash(
            clashInput(self, published, workspace.getStatus() == ResourceStatus.Attached),
            others,
        )
    }

    /**
     * When someone arrives: if we clash with someone who joined earlier, move to a free name and
     * color. Clients opened together cannot see each other when they pick, so this cannot be done
     * only once.
     */
    private fun resolveClash(self: ChatPresence?, others: List<ChatPresence>) {
        val s = _state.value
        if (cleared || s.loading || s.offline || offlineFlag) return
        val (name, color) = nextIdentity(self, others, lastPut) ?: return
        val resolved = name to color
        val previous = identity
        lastPut = resolved
        identity = resolved
        val put = putPresence(mapOf("name" to name, "color" to color))
        viewModelScope.launch {
            val ok = try {
                put.await().isSuccess
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!ok) {
                // Nothing was published: forget the guess so the next presence event tries again
                // instead of waiting for a read-back that will not come.
                Timber.w("Could not publish the resolved identity")
                if (lastPut == resolved) lastPut = null
                if (identity == resolved) identity = previous
            }
        }
    }

    // ---- Channels --------------------------------------------------------------------------

    /**
     * Opens [channelId]; ignored while a switch is under way or the client is offline. After a
     * failed switch any channel, the same one included, may be tried again.
     */
    fun selectChannel(channelId: String) {
        val s = _state.value
        if (s.offline || s.switching) return
        if (!s.switchFailed && (channelId == s.openId || !s.channelReady)) return
        viewModelScope.launch { openChannel(channelId, announce = true) }
    }

    /** Tries the channel that failed to open again. */
    fun retryChannel() = selectChannel(_state.value.openId)

    private suspend fun openChannel(channelId: String, announce: Boolean) {
        _state.update {
            it.copy(
                openId = channelId,
                channelReady = false,
                switching = true,
                switchFailed = false,
                toggleFailed = false,
                recoveryFailed = false,
                messages = emptyList(),
                threadId = null,
            )
        }
        typingIdle?.cancel()
        typing = false
        if (announce && !cleared) {
            putPresence(
                mapOf("channelId" to channelId, "typing" to "false"),
            )
        }
        // Forget the old document before it is detached, so nothing keeps writing to it.
        val old = channelDoc
        channelDoc = null
        channelJob?.cancel()
        channelJob = null
        var doc: Document? = null
        var reusedDoc: Document? = null
        val gate = channelGate // captured: a reclaim may replace the field mid-attach
        try {
            // Tracked, so a screen that takes over meanwhile waits for this detach too. Not
            // cancellable: a hand-over cancels this screen's jobs, but the detach RPC goes on,
            // so the tracking must end only when the detach (or its keep or release) is done.
            val detaching = clientHolder.trackAttach()
            try {
                withContext(NonCancellable) { old?.let { detachOrKeep(it) } }
            } finally {
                detaching.complete()
            }
            awaitReleases()
            if (cleared) return
            val key = channelKey(prefix, channelId)
            // A kept document of a replaced client is gone with that client: closed, not resumed.
            val reused = kept.remove(key)?.takeUnless {
                clientHolder.isOrphaned(it).also { orphan -> if (orphan) it.close() }
            }
            reusedDoc = reused
            if (reused == null) {
                check(clientHolder.settle(key, ::detach)) { "the channel is still attached" }
            }
            val opening = reused ?: Document(key)
            doc = opening
            // Collect before the attach so no event is missed.
            channelJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                opening.events.collect { guarded("channel event") { onChannelEvent(opening, it) } }
            }
            withContext(NonCancellable) {
                val tracking = clientHolder.trackAttach()
                gate.begin()
                try {
                    openOrResume(reused, opening, key, channelId, tracking)
                } finally {
                    // See `connect`: released here because the cancellation of a cleared screen
                    // would throw as this block returns.
                    if (gate.end()) release(opening)
                    tracking.complete()
                }
            }
            if (cleared) return
            channelDoc = opening
            refreshChannel(opening)
            _state.update { it.copy(channelReady = true, switching = false) }
            reconcileOpenChannel()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("Could not open channel %s: %s", channelId, e::class.java.simpleName)
            channelJob?.cancel()
            channelJob = null
            // The old document is already detached, so the failed switch is recovered by choosing
            // a channel again (`switchFailed`). The new one either never attached (close it) or
            // did, and failed afterwards (the SDK registers it before `initialRoot` runs, for
            // example over the size limit): then it is detached, or retained until that works,
            // never forgotten. A cleared screen's gate has released it already, and a reused
            // kept document is owned by `kept` again (see `openOrResume`), never also released.
            if (doc != null && !cleared && doc !== reusedDoc) {
                if (doc.getStatus() == ResourceStatus.Attached) release(doc) else doc.close()
            }
            _state.update { it.afterSwitchFailure(e) }
        }
    }

    /** Resumes a document kept after a failed detach, or attaches a new one. */
    private suspend fun openOrResume(
        reused: Document?,
        opening: Document,
        key: String,
        channelId: String,
        tracking: Job,
    ) {
        if (reused != null) {
            // Still attached after a failed detach: resume it instead of attaching again.
            try {
                client.changeSyncMode(reused, Client.SyncMode.Realtime)
            } catch (e: Exception) {
                // Still attached: keep it for the next try, or release it for good if this
                // screen was handed over meanwhile and its `kept` is gone.
                if (cleared) release(reused) else kept[key] = reused
                throw e
            }
        } else {
            clientHolder.attachWithRecovery(
                canRecover = { !cleared },
                onNewClient = { moveWorkspaceIfOrphaned(tracking) },
            ) { on ->
                attachWithRetry(tracking) {
                    clientHolder.bind(opening, on)
                    on.attachDocument(
                        document = opening,
                        initialRoot = channelInitialRoot(channelId),
                        disablePresence = true,
                    ).await().getOrThrow()
                }
            }
        }
    }

    private suspend fun onChannelEvent(doc: Document, event: Document.Event) {
        when (event) {
            is Document.Event.LocalChange,
            is Document.Event.RemoteChange,
            is Document.Event.Snapshot,
            -> refreshChannel(doc)

            is Document.Event.SyncStatusChanged.Synced -> {
                val s = _state.value
                if (!s.offline && s.pendingIds.isNotEmpty() && !doc.hasLocalChanges()) {
                    _state.update { it.copy(pendingIds = emptySet()) }
                }
            }

            else -> Unit
        }
    }

    /** Documents whose detach failed: still attached, paused, reused when their channel opens. */
    private val kept = mutableMapOf<String, Document>()

    /** Detaches [doc] and closes it. Returns false, with the error logged, when the detach fails. */
    private suspend fun detach(doc: Document): Boolean {
        if (clientHolder.isOrphaned(doc)) {
            // Its client was replaced and stopped: nothing is sent to the server for it.
            doc.close()
            return true
        }
        try {
            client.detachDocument(doc).await().getOrThrow()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("Could not detach %s: %s", doc.getKey(), e::class.java.simpleName)
            return false
        }
        doc.close()
        return true
    }

    /**
     * Detaches [doc]. A document that is still attached is never closed: it is paused with
     * [Client.SyncMode.Manual] and kept to be reused, or detached again, when its channel opens.
     */
    private suspend fun detachOrKeep(doc: Document) {
        if (detach(doc)) return
        runCatching { client.changeSyncMode(doc, Client.SyncMode.Manual) }
        if (cleared) {
            // The screen was handed over meanwhile and its `kept` is gone: release it for good.
            release(doc)
        } else {
            kept[doc.getKey()] = doc
        }
    }

    /**
     * Waits for the releases of an earlier screen, at most [RELEASE_WAIT_MILLIS]: a stuck release
     * must not keep this screen from opening.
     */
    private suspend fun awaitReleases(except: Job? = null) {
        if (withTimeoutOrNull(RELEASE_WAIT_MILLIS) { clientHolder.awaitReleased(except) } == null) {
            Timber.w("An earlier release is still running; continuing")
        }
    }

    /**
     * Releases [doc] from outside the screen's lifetime: detaches it if it is attached, else only
     * closes it (it never attached). A detach that fails leaves the document with the holder.
     * Never called for a document whose attach is still running; that attach releases its own
     * document (see [AttachGate]).
     */
    private fun release(doc: Document) {
        clientHolder.release {
            if (client.isActive && doc.getStatus() == ResourceStatus.Attached) {
                if (!detach(doc)) {
                    // Still attached: pause it and keep it owned, so it is never closed and the
                    // next attach of its key retries the detach (see `settle`).
                    runCatching { client.changeSyncMode(doc, Client.SyncMode.Manual) }
                    clientHolder.retain(doc)
                }
            } else {
                doc.close()
            }
        }
    }

    // ---- Writing ---------------------------------------------------------------------------

    private fun putPresence(values: Map<String, String>) =
        workspace.updateAsync { _, presence -> presence.put(values) }

    /** Sends the typing flag only when it changes; nothing is sent while going or being offline. */
    private fun setTyping(next: Boolean) {
        if (cleared || offlineFlag || typing == next) return
        typing = next
        putPresence(mapOf("typing" to next.toString()))
    }

    /** The composer text changed: typing starts, and stops after [TYPING_IDLE_MILLIS] of silence. */
    fun onDraftChanged(text: String) {
        if (cleared) return
        typingIdle?.cancel()
        if (text.isBlank()) {
            setTyping(false)
            return
        }
        setTyping(true)
        typingIdle = viewModelScope.launch {
            delay(TYPING_IDLE_MILLIS)
            setTyping(false)
        }
    }

    fun onComposerBlur() {
        typingIdle?.cancel()
        setTyping(false)
    }

    private fun onWrite(id: String) {
        if (offlineFlag) _state.update { it.copy(pendingIds = it.pendingIds + id) }
    }

    /**
     * Applies [write] to [doc] locally and reports whether it changed the document. A write the
     * document refused (a channel at its size limit) or that found nothing to write to (a reply
     * whose parent was trimmed) is false. It does not wait for the server, so offline writes work.
     */
    private suspend fun writeLocal(
        doc: Document,
        write: (dev.yorkie.document.json.JsonObject) -> Boolean,
    ): Boolean {
        var applied = false
        return try {
            val result = doc.updateAsync { root, _ -> applied = write(root) }.await()
            result.isSuccess && applied
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("Could not write locally: %s", e::class.java.simpleName)
            false
        }
    }

    /**
     * Sends [text] to the open channel. Returns true only when the message was written locally;
     * the caller keeps the draft otherwise. False too when there is nothing to send.
     */
    suspend fun send(text: String): Boolean {
        if (cleared || !_state.value.canWrite) return false
        val doc = channelDoc ?: return false
        val clean = cleanText(text) ?: return false
        val me = _state.value.me
        val id = newId()
        val message = Message(
            Reply(id, me.userId, me.name, me.color, clean, isoTime(Date())),
            reactions = EMOJIS.associateWith { emptySet() },
            replies = emptyList(),
        )
        if (!writeLocal(doc) { addMessage(it, message) }) return false
        // Handed over, cleared or switched meanwhile: the draft stays, no pending mark is left.
        if (cleared || channelDoc !== doc) return false
        onWrite(id)
        onComposerBlur()
        return true
    }

    /** Like [send], for a reply in the thread of [messageId]. */
    suspend fun sendReply(messageId: String, text: String): Boolean {
        if (cleared || !_state.value.canWrite) return false
        val doc = channelDoc ?: return false
        val clean = cleanText(text) ?: return false
        val me = _state.value.me
        val id = newId()
        val reply = Reply(id, me.userId, me.name, me.color, clean, isoTime(Date()))
        if (!writeLocal(doc) { addReply(it, messageId, reply) }) return false
        if (cleared || channelDoc !== doc) return false
        onWrite(id)
        return true
    }

    fun react(messageId: String, emoji: String) {
        if (cleared) return
        val doc = channelDoc ?: return
        val userId = _state.value.me.userId
        doc.updateAsync { root, _ -> toggleReaction(root, messageId, emoji, userId) }
    }

    fun openThread(messageId: String?) = _state.update { it.copy(threadId = messageId) }

    // ---- Offline ---------------------------------------------------------------------------

    /**
     * Goes offline or back online. Offline pauses both documents with `SyncMode.Manual`; that ends
     * their watch streams, so the others see this client leave and it sees only itself, and what it
     * writes meanwhile waits locally. Back online, both resume `Realtime` and the waiting changes
     * are pushed. Same sequence as the JS example's `toggleOffline`.
     */
    fun toggleOffline() {
        if (cleared) return
        val ch = channelDoc ?: return
        val s = _state.value
        if (s.switching || !s.channelReady) return
        _state.update { it.copy(switching = true, toggleFailed = false) }
        viewModelScope.launch {
            if (!s.offline) goOffline(ch) else goOnline(ch)
            _state.update { it.copy(switching = false) }
            reconcileOpenChannel()
        }
    }

    private suspend fun goOffline(ch: Document) {
        if (cleared) return
        // From here on, write as if offline: no typing flags, and what is sent is marked until it
        // is pushed.
        offlineFlag = true
        try {
            // Clear "is typing" first, while the others can still hear it.
            typingIdle?.cancel()
            typing = false
            workspace.updateAsync { _, p -> p.put(mapOf("typing" to "false")) }.await().getOrThrow()
            client.syncAsync(workspace).await().getOrThrow()
            client.changeSyncMode(ch, Client.SyncMode.Manual)
            client.changeSyncMode(workspace, Client.SyncMode.Manual)
            _state.update { it.copy(offline = true, status = ConnectionStatus.Offline) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("Could not go offline: %s", e::class.java.simpleName)
            offlineFlag = false
            _state.update { it.copy(toggleFailed = true) }
            runCatching { client.changeSyncMode(ch, Client.SyncMode.Realtime) }
            runCatching { client.changeSyncMode(workspace, Client.SyncMode.Realtime) }
        }
    }

    private suspend fun goOnline(ch: Document) {
        if (cleared) return
        try {
            client.changeSyncMode(ch, Client.SyncMode.Realtime)
            client.changeSyncMode(workspace, Client.SyncMode.Realtime)
        } catch (e: Exception) {
            // Stay offline as a whole rather than half online.
            Timber.w("Could not go online: %s", e::class.java.simpleName)
            _state.update { it.copy(toggleFailed = true) }
            runCatching { client.changeSyncMode(ch, Client.SyncMode.Manual) }
            runCatching { client.changeSyncMode(workspace, Client.SyncMode.Manual) }
            return
        }
        offlineFlag = false
        lastPut = null // what was put while paused is judged by what is read back now
        _state.update { it.copy(offline = false, status = ConnectionStatus.Connected) }
        // Clashes are not resolved while offline; check what arrived meanwhile.
        onPresences()
        // Realtime pushes what waited; this sync only tells us when. If it fails the marks stay
        // until a later sync succeeds.
        val pushed = runCatching { client.syncAsync(ch).await().getOrThrow() }
        runCatching { client.syncAsync(workspace).await().getOrThrow() }
        if (pushed.isSuccess && !ch.hasLocalChanges()) {
            _state.update { it.copy(pendingIds = emptySet()) }
        }
    }

    override fun handOver() {
        handedOver = true
        releaseAll()
    }

    /** Set by [handOver]; cleared once this screen has taken its documents back. */
    private var handedOver = false

    /** Set by [onCleared]: this ViewModel is gone for good and is never taken back. */
    private var destroyed = false

    /**
     * Called when the screen starts. A screen that another one took over from (a second chat
     * activity was started on top of this one) is stopped but not cleared, so Back can resume it
     * with this ViewModel: it then takes the client's documents back and connects again from
     * scratch (after the other screen's releases). Does nothing for a screen that was never handed
     * over, which includes a rotation (the ViewModel survives it untouched).
     */
    fun reclaimIfHandedOver() {
        if (!handedOver || destroyed) return
        handedOver = false
        clientHolder.takeOver(this)
        // Reset at once, so a screen that takes over again meanwhile runs `releaseAll` normally
        // and cancels the connect below. `connect` itself waits for the other screen's releases.
        // Changes written offline and not yet pushed are dropped: their document was released.
        released = false
        cleared = false
        workspace = Document(prefix)
        channelDoc = null
        workspaceGate = AttachGate()
        channelGate = AttachGate()
        typing = false
        offlineFlag = false
        identity = initialUser.name to initialUser.color
        lastPut = null
        _state.value = ChatUiState(me = initialUser, openId = initialUser.channelId)
        viewModelScope.launch { connect() }
    }

    override fun onCleared() {
        destroyed = true
        releaseAll()
        clientHolder.relinquish(this)
        super.onCleared()
    }

    private var released = false

    /**
     * The client outlives this ViewModel, so detach what is attached. The holder runs the detaches
     * one after the other and the next screen waits for them. A document whose attach is still
     * running is not released here: that attach releases it when it ends. Runs once, whether the
     * next screen took over first or this one was cleared first.
     */
    private fun releaseAll() {
        if (released) return
        released = true
        cleared = true
        // Stop what this screen was doing: a switch that is half way must not go on to attach a
        // channel the next screen may already be attaching. An attach under `NonCancellable`
        // still runs to its end and releases its own document.
        viewModelScope.coroutineContext.cancelChildren()
        typingIdle?.cancel()
        workspaceJobs.clear()
        channelJob = null
        channelGate.clear()
        channelDoc?.let(::release)
        channelDoc = null
        kept.values.forEach(::release)
        kept.clear()
        if (workspaceGate.clear()) release(workspace)
    }

    // Last, so that every property above is initialized before `connect()` runs: it starts
    // synchronously on the immediate main dispatcher.
    init {
        // The previous screen, if it is still around, releases its documents now.
        clientHolder.takeOver(this)
        viewModelScope.launch { connect() }
    }

    companion object {
        private const val TYPING_IDLE_MILLIS = 3000L
        private const val RELEASE_WAIT_MILLIS = 10_000L

        fun provideFactory(
            prefix: String,
            clientHolder: ChatClientHolder,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer { ChatViewModel(prefix, clientHolder) }
        }
    }
}
