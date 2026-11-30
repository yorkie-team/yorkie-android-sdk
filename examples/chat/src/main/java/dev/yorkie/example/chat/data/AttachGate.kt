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

/**
 * Decides who releases a document when the screen is cleared while an attach of that document may
 * be running. The attach cannot be cancelled and finishes after the screen is gone, so exactly one
 * side must release the document: [clear] when no attach is running, [end] when one was.
 *
 * Used from the main thread only, like the code that calls it.
 */
class AttachGate {
    private var inFlight = false

    /** Whether the screen has been cleared. */
    var cleared = false
        private set

    /** An attach is about to start. */
    fun begin() {
        inFlight = true
    }

    /**
     * The attach finished, whether it worked or not. Returns true when the screen was cleared
     * meanwhile: the caller must release the document (detach it if it attached, else close it).
     */
    fun end(): Boolean {
        inFlight = false
        return cleared
    }

    /**
     * The screen is cleared. Returns true when no attach is running, so the caller must release
     * the document now; false when [end] will tell the running attach to do it.
     */
    fun clear(): Boolean {
        cleared = true
        return !inFlight
    }
}
