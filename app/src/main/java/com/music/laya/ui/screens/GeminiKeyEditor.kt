package com.music.laya.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.laya.R
import com.music.laya.data.lyrics.HangulLyrics
import com.music.laya.data.settings.AppSettings
import com.music.laya.ui.components.AddonEditorAlert
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.launch

/**
 * The Gemini API key behind the lyrics' Hangul pronunciation, on the card an
 * addon is added with. Mounted from MainActivity, like [SignatureApiEditor],
 * for the same reason.
 *
 * Saves only a key Google answers to; removing it leaves the built-in rules.
 */
@Composable
fun GeminiKeyEditor(hazeState: HazeState, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val stored by AppSettings.geminiApiKey.collectAsStateWithLifecycle()
    // Seeded once, so typing is never overwritten by the stored value.
    var input by remember { mutableStateOf(stored) }
    var status by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var busy by remember { mutableStateOf(false) }

    val outcomes = mapOf(
        HangulLyrics.KeyCheck.Ok to stringResource(R.string.gemini_key_ok),
        HangulLyrics.KeyCheck.Rejected to stringResource(R.string.gemini_key_rejected),
        HangulLyrics.KeyCheck.Quota to stringResource(R.string.gemini_key_quota),
        HangulLyrics.KeyCheck.Failed to stringResource(R.string.gemini_key_failed),
    )

    fun check(onGood: () -> Unit) {
        busy = true
        status = null
        scope.launch {
            val result = HangulLyrics.checkKey(input)
            busy = false
            // A key at its quota is still a working key: worth keeping.
            val good = result == HangulLyrics.KeyCheck.Ok || result == HangulLyrics.KeyCheck.Quota
            status = outcomes.getValue(result) to good
            if (good) onGood()
        }
    }

    AddonEditorAlert(
        hazeState = hazeState,
        title = stringResource(R.string.gemini_key_title),
        description = stringResource(R.string.gemini_key_description),
        urlValue = input,
        // A result describes the key it was run against, so editing clears it.
        onUrlChange = {
            input = it.trim()
            status = null
        },
        urlPlaceholder = stringResource(R.string.gemini_key_hint),
        status = status?.first,
        statusIsGood = status?.second == true,
        testing = busy,
        canSubmit = input.isNotBlank(),
        onTest = { check {} },
        onSave = {
            check {
                AppSettings.setGeminiApiKey(input)
                onDismiss()
            }
        },
        onRemove = {
            AppSettings.setGeminiApiKey("")
            onDismiss()
        }.takeIf { stored.isNotBlank() },
        removeLabel = stringResource(R.string.remove),
        onDismiss = onDismiss,
    )
}
