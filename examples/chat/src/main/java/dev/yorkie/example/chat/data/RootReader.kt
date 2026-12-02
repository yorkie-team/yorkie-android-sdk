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

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Orders the reads of one document's root, so a slow read that started earlier never overwrites
 * the result of a read that started later. A read takes a number with [begin] before it starts
 * and is applied only if [accept] still says it is the newest one applied so far.
 *
 * Used from the main thread only, like the code that calls it.
 */
class ReadSequence {
    private var issued = 0L
    private var applied = 0L

    /** A read is about to start. */
    fun begin(): Long = ++issued

    /** Whether the read numbered [seq] may be applied: no later read has been applied yet. */
    fun accept(seq: Long): Boolean {
        if (seq <= applied) return false
        applied = seq
        return true
    }
}

/**
 * Runs [read] on [dispatcher] (by default `Dispatchers.Default`) and returns its result. Reading
 * the root stringifies and parses the whole document, which grows with what peers write, so it
 * must not run on the main thread; the caller applies the result to the UI state on its own.
 */
suspend fun <T> readOffMain(
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    read: suspend () -> T,
): T = withContext(dispatcher) { read() }
