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

package dev.yorkie.example.chat

import android.app.Application
import dev.yorkie.core.Client
import dev.yorkie.example.chat.data.ChatClientHolder
import dev.yorkie.example.core.common.logger.YorkieLogger

class MainApplication : Application() {

    /** The one client the whole app uses: the workspace and the open channel attach on it. */
    val clientHolder: ChatClientHolder by lazy {
        ChatClientHolder(newClient(), ::newClient)
    }

    private fun newClient() = Client(
        options = Client.Options(apiKey = BuildConfig.YORKIE_API_KEY),
        host = BuildConfig.YORKIE_SERVER_URL,
    )

    override fun onCreate() {
        super.onCreate()
        YorkieLogger.initLogger()
    }
}
