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

package dev.yorkie.example.chat.ui.theme

import androidx.compose.material.MaterialTheme
import androidx.compose.material.lightColors
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// yorkie.dev's "Shared Canvas": warm neutrals, orange for the brand, the other hues for people
// only (the same tokens as the JS example's App.css).
val Gray900 = Color(0xFF332E2B)
val Gray700 = Color(0xFF6E6966)
val Gray500 = Color(0xFFA6A19E)
val Gray300 = Color(0xFFE2DEDB)
val Gray200 = Color(0xFFEFECEB)
val Gray100 = Color(0xFFF5F3F1)
val Gray000 = Color(0xFFFEFDFB)
val Orange = Color(0xFFFC8539)
val Success = Color(0xFF10B266)
val Danger = Color(0xFFE93D47)

/** The color of a person's `color` presence value. Unknown values read as blue. */
fun peerColor(name: String): Color = when (name) {
    "green" -> Color(0xFF23C176)
    "purple" -> Color(0xFF855CF9)
    "yellow" -> Color(0xFFFDC433)
    "red" -> Color(0xFFF44954)
    "orange" -> Orange
    else -> Color(0xFF3C9AF1)
}

private val Palette = lightColors(
    primary = Orange,
    primaryVariant = Orange,
    secondary = Orange,
    background = Gray000,
    surface = Gray000,
    onPrimary = Color.White,
    onSecondary = Color.White,
    onBackground = Gray900,
    onSurface = Gray900,
)

@Composable
fun ChatTheme(content: @Composable () -> Unit) {
    MaterialTheme(colors = Palette, content = content)
}
