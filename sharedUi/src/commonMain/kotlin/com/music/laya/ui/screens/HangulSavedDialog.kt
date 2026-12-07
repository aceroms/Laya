package com.music.laya.ui.screens

import com.music.laya.sharedui.resources.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.music.laya.data.lyrics.HangulLyrics
import com.music.laya.platform.localDateTime
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * The Hangul pronunciations saved on the device, song by song: newest first
 * or by name, to pick some and delete them, or to delete them all.
 *
 * Deleting the picked ones happens at once — they were chosen one by one.
 * [onDeleteAll] hands over to the settings page's own confirmation instead.
 */
@Composable
internal fun HangulSavedDialog(
    onDismiss: () -> Unit,
    onDeleteAll: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var songs by remember { mutableStateOf<List<HangulLyrics.SavedSong>?>(null) }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    // 0: newest first, 1: by name.
    var order by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { songs = HangulLyrics.list() }

    val shown = remember(songs, order) {
        val all = songs.orEmpty()
        if (order == 0) {
            all.sortedByDescending { it.savedAtMs }
        } else {
            // Untitled ones last, then by title and artist.
            all.sortedWith(
                compareBy<HangulLyrics.SavedSong> { it.title == null }
                    .thenBy { it.title?.lowercase().orEmpty() }
                    .thenBy { it.artist?.lowercase().orEmpty() },
            )
        }
    }

    val untitled = stringResource(Res.string.hangul_saved_untitled)
    val geminiLabel = stringResource(Res.string.hangul_lyrics_order_gemini)
    val rulesLabel = stringResource(Res.string.hangul_lyrics_order_rules)
    val standInLabel = stringResource(Res.string.hangul_saved_stand_in)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.hangul_lyrics_saved_list)) },
        text = {
            Column {
                SegmentedControl(
                    options = listOf(
                        stringResource(Res.string.hangul_saved_sort_recent),
                        stringResource(Res.string.hangul_saved_sort_name),
                    ),
                    selectedIndex = order,
                    onSelect = { order = it },
                )
                Spacer(Modifier.height(12.dp))
                val list = songs
                when {
                    list == null -> Text(
                        stringResource(Res.string.hangul_saved_loading),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    list.isEmpty() -> Text(
                        stringResource(Res.string.hangul_saved_empty),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    else -> {
                        TextButton(
                            onClick = {
                                picked = if (picked.size == list.size) emptySet() else list.map { it.id }.toSet()
                            },
                        ) {
                            Text(
                                stringResource(
                                    if (picked.size == list.size) {
                                        Res.string.hangul_saved_select_none
                                    } else {
                                        Res.string.hangul_saved_select_all
                                    },
                                ),
                            )
                        }
                        // A plain scrolling column: a lazy list inside a dialog's
                        // content has no fixed height to measure against.
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            shown.forEach { song ->
                                val checked = song.id in picked
                                val method = when {
                                    song.method == HangulLyrics.Method.Gemini && song.ruleLines > 0 ->
                                        stringResource(Res.string.hangul_saved_mixed, song.ruleLines.toString())
                                    song.method == HangulLyrics.Method.Gemini -> geminiLabel
                                    song.geminiProblem != null -> standInLabel
                                    else -> rulesLabel
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { picked = if (checked) picked - song.id else picked + song.id }
                                        .padding(vertical = 4.dp),
                                ) {
                                    Checkbox(checked = checked, onCheckedChange = null)
                                    Spacer(Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = song.title ?: untitled,
                                            style = MaterialTheme.typography.bodyLarge,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = listOfNotNull(
                                                song.artist?.takeIf { it.isNotBlank() },
                                                method,
                                                song.savedAtMs.takeIf { it > 0L }?.let(::localDateTime),
                                            ).joinToString(" · "),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = picked.isNotEmpty(),
                onClick = {
                    val ids = picked
                    picked = emptySet()
                    scope.launch {
                        HangulLyrics.remove(ids)
                        songs = HangulLyrics.list()
                    }
                },
            ) {
                Text(stringResource(Res.string.hangul_saved_delete_selected, picked.size.toString()))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(enabled = !songs.isNullOrEmpty(), onClick = onDeleteAll) {
                    Text(stringResource(Res.string.hangul_saved_delete_all))
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(Res.string.close))
                }
            }
        },
    )
}
