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
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Owns the app's shared [Client]. It activates the client once, however many callers ask at the
 * same time, and serialises the release of documents: a screen that is left detaches its
 * documents here, and the next screen waits for that before attaching the same keys, so a quick
 * leave and reopen never meets "already attached".
 */
class ChatClientHolder(val client: Client) {
    private val mutex = Mutex()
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
     * A retained document that is no longer attached (the client was deactivated meanwhile) is
     * only closed. Call it after [awaitReleased], so that the release that retained it is over.
     */
    suspend fun settle(key: String, detach: suspend (Document) -> Boolean): Boolean {
        val doc = synchronized(this) { retained[key] } ?: return true
        if (!client.isActive || doc.getStatus() != ResourceStatus.Attached) {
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
