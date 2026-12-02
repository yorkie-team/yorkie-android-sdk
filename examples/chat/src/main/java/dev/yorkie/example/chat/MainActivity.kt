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

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import dev.yorkie.example.chat.data.roomPrefix
import dev.yorkie.example.chat.ui.ChatScreen
import dev.yorkie.example.chat.ui.ChatViewModel
import dev.yorkie.example.chat.ui.theme.ChatTheme
import java.util.Date
import timber.log.Timber

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // The public daily room by default, as in the JS example. A "key" extra selects another
        // room (e.g. `adb shell am start ... --es key my-room`); an unusable key is ignored.
        val requested = intent?.getStringExtra(EXTRA_ROOM_KEY)
        val prefix = roomPrefix(requested, Date())
        if (requested != null && requested != prefix) {
            Timber.w("Ignoring the room key extra: not a usable document key")
        }

        val clientHolder = (application as MainApplication).clientHolder
        viewModel = ViewModelProvider(
            this,
            ChatViewModel.provideFactory(prefix, clientHolder),
        )[ChatViewModel::class.java]
        val screenModel = viewModel
        setContent {
            ChatTheme {
                Surface(
                    modifier = Modifier.fillMaxSize().statusBarsPadding(),
                    color = MaterialTheme.colors.background,
                ) {
                    ChatScreen(screenModel)
                }
            }
        }
    }

    private lateinit var viewModel: ChatViewModel

    override fun onStart() {
        super.onStart()
        // Back from a second chat screen that had taken over: connect again (see the method).
        viewModel.reclaimIfHandedOver()
    }

    private companion object {
        const val EXTRA_ROOM_KEY = "key"
    }
}
