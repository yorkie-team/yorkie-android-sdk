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
import dev.yorkie.core.ResourceStatus
import dev.yorkie.document.Document
import dev.yorkie.util.YorkieException
import java.util.Collections
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The attach could not be recovered on a new client; [cause] is the original refusal. */
class ClientRecoveryFailed(cause: Throwable) :
    Exception("Could not recover the attachment on a new client", cause)

/**
 * Owns the app's shared [Client]. It activates the client once, however many callers ask at the
 * same time, and serialises the release of documents: a screen that is left detaches its
 * documents here, and the next screen waits for that before attaching the same keys, so a quick
 * leave and reopen never meets "already attached".
 *
 * When the server keeps an attachment this client never learnt about (an attach whose response
 * was lost), every later attach of that key by the client is refused with
 * `ErrDocumentAlreadyAttached`, and only a new client gets out. [attachWithRecovery] then swaps
 * in a fresh client built by [newClient] and activated by [activate]. The failed client is only
 * stopped locally with [retire] (`Client.close`) and dropped: it is never detached or
 * deactivated, because on the server a detach removes the document when the project removes
 * documents on detach and no other client has it attached, and a re-attach would push changes
 * the server already has.
 */
class ChatClientHolder(
    client: Client,
    private val newClient: (() -> Client)? = null,
    private val activate: suspend (Client) -> Unit = { it.activateAsync().await().getOrThrow() },
    private val retire: (Client) -> Unit = { it.close() },
) {
    /** The client in use. Replaced by [attachWithRecovery]; callers read it at the time of use. */
    @Volatile
    var client: Client = client
        private set

    private val mutex = Mutex()
    private val owners = Collections.synchronizedMap(WeakHashMap<Document, Client>())
    private val releaseScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var lastRelease: Job? = null

    /**
     * Activates the shared client unless it is already active. Concurrent callers wait for the
     * same activation instead of starting another one.
     */
    suspend fun ensureActive() {
        if (client.isActive) return
        mutex.withLock {
            if (client.isActive) return
            client.activateAsync().await().getOrThrow()
        }
    }

    /** Records that [doc] is about to be attached on [on], before the attach starts. */
    fun bind(doc: Document, on: Client) {
        owners[doc] = on
    }

    /**
     * Whether [doc] belongs to a client that was replaced. Nothing may be sent for it: its client
     * is stopped, and the server must not get a detach for it. It is only closed locally.
     */
    fun isOrphaned(doc: Document): Boolean {
        val owner = owners[doc] ?: return false
        return owner !== client
    }

    /**
     * Swaps in a fresh, activated client for [failed] and retires [failed] locally. Returns true
     * when the holder now has a client other than [failed] (another caller may have swapped it
     * already), false when there is no way to build one or the new one could not be activated
     * (the holder then keeps [failed]).
     */
    suspend fun replaceClient(failed: Client): Boolean {
        val factory = newClient ?: return false
        mutex.withLock {
            if (client !== failed) return true
            val fresh = factory()
            try {
                activate(fresh)
            } catch (e: CancellationException) {
                retire(fresh)
                throw e
            } catch (e: Exception) {
                retire(fresh)
                return false
            }
            client = fresh
        }
        // Local only, off the caller's thread: stops the sync loops and watch streams, sends
        // neither a detach nor a deactivate.
        withContext(Dispatchers.IO) { retire(failed) }
        return true
    }

    /**
     * Runs [attach] on the current client. When it fails with `ErrDocumentAlreadyAttached` and
     * [canRecover] allows it, replaces the client (see [replaceClient]), calls [onNewClient] so
     * the caller can re-attach the documents it still holds on the old client (the chat screen
     * re-attaches its workspace), and runs [attach] once more
     * on it. Throws [ClientRecoveryFailed] when no new client could be made or the new one is
     * refused the same way, and whatever else the second attempt throws. Any other failure is
     * thrown as it is.
     */
    suspend fun attachWithRecovery(
        canRecover: () -> Boolean = { true },
        onNewClient: suspend () -> Unit = {},
        attach: suspend (Client) -> Unit,
    ) {
        val used = client
        try {
            attach(used)
        } catch (e: YorkieException) {
            if (e.code != YorkieException.Code.ErrDocumentAlreadyAttached || !canRecover()) throw e
            if (!replaceClient(used)) throw ClientRecoveryFailed(e)
            onNewClient()
            try {
                attach(client)
            } catch (again: YorkieException) {
                // Refused on a fresh client too: not a reachability problem, and not looped.
                if (again.code == YorkieException.Code.ErrDocumentAlreadyAttached) {
                    throw ClientRecoveryFailed(again)
                }
                throw again
            }
        }
    }

    /** A screen that holds documents of the shared client. */
    interface Owner {
        /**
         * Release everything this owner holds now, and ignore the documents from here on. Called
         * when the next screen takes over; a later clearing of this owner must then do nothing.
         */
        fun handOver()
    }

    private var owner: Owner? = null

    /**
     * [next] becomes the owner of the client's documents, and the previous owner releases its
     * own right away. Android can start the next screen before it has cleared the one that was
     * left, so the old screen's documents are still attached when the new one begins and
     * waiting for the old screen's clearing would never see them.
     */
    @Synchronized
    fun takeOver(next: Owner) {
        val previous = owner
        owner = next
        previous?.handOver()
    }

    /** [owner] was cleared: it is no longer the owner, unless a later screen took over already. */
    @Synchronized
    fun relinquish(owner: Owner) {
        if (this.owner === owner) this.owner = null
    }

    /** Runs [block] after every earlier release; it outlives the screen that asked for it. */
    @Synchronized
    fun release(block: suspend () -> Unit) {
        val previous = lastRelease
        lastRelease = releaseScope.launch {
            previous?.join()
            block()
        }
    }

    private val retained = mutableMapOf<String, Document>()

    /**
     * Keeps [doc], whose detach failed and which is therefore still registered with the client,
     * until a later detach succeeds. It must not be closed meanwhile, and its key cannot be
     * attached again: [settle] retries the detach before the next attach of that key.
     */
    @Synchronized
    fun retain(doc: Document) {
        retained[doc.getKey()] = doc
    }

    /** Whether a document of [key] is retained after a failed detach. */
    @Synchronized
    fun isRetained(key: String): Boolean = key in retained

    /**
     * Makes [key] free to attach: retries the detach of its retained document with [detach], which
     * returns true when the document is detached and closed. Returns false when the document is
     * still attached, so the caller must not attach the key; it stays retained for the next try.
     * A retained document that is no longer attached (the client was deactivated meanwhile) or
     * belongs to a replaced client is only closed. Call it after [awaitReleased], so that the
     * release that retained it is over.
     */
    suspend fun settle(key: String, detach: suspend (Document) -> Boolean): Boolean {
        val doc = synchronized(this) { retained[key] } ?: return true
        if (!client.isActive || doc.getStatus() != ResourceStatus.Attached || isOrphaned(doc)) {
            synchronized(this) { retained.remove(key) }
            doc.close()
            return true
        }
        if (!detach(doc)) return false
        synchronized(this) { retained.remove(key) }
        return true
    }

    private val attaches = mutableSetOf<CompletableJob>()

    /**
     * Registers an attach that is about to start and returns the job to complete once the attach
     * has finished and whatever must follow it (releasing the document, when its screen was left
     * meanwhile) has been queued. An attach cannot be cancelled, so a screen that is left while
     * one is running leaves it behind, and the next screen must not attach the same key before it
     * is over (`ErrAlreadyAttached`): [awaitReleased] waits for these too.
     */
    @Synchronized
    fun trackAttach(): CompletableJob = Job().also { job ->
        attaches += job
        job.invokeOnCompletion {
            synchronized(this) { attaches -= job }
        }
    }

    /**
     * Waits until every attach tracked and every release asked for so far has finished, except
     * [except] (the caller's own attach, which would otherwise wait for itself).
     */
    suspend fun awaitReleased(except: Job? = null) {
        while (true) {
            val pending = synchronized(this) { attaches.toList() + listOfNotNull(lastRelease) }
                .filter { it.isActive && it !== except }
            if (pending.isEmpty()) return
            pending.forEach { it.join() }
        }
    }
}
