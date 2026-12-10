/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.components.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.mozilla.fenix.R

private val SheetBg = Color(0xF015171F)
private val SheetBorder = Color(0x33FFFFFF)
private val AccentColor = Color(0xFF7F9DFF)
private val AccentBg = Color(0x335847F5)
private val RowBg = Color(0x14FFFFFF)
private val TextPrimary = Color(0xFFF3F4F8)
private val TextSecondary = Color(0xFFA7AAB8)

private val SPEED_CHOICES = listOf(0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 2.5f, 3.0f)

/**
 * Which overlay picker sheet is currently open in [NovaVideoPlayerScreen].
 */
enum class PlayerSheetKind {
    NONE,
    QUALITY,
    SPEED,
    TRACKS,
    DOWNLOAD,
}

/**
 * Selectable audio or subtitle track discovered from ExoPlayer or yt-dlp.
 */
data class PlayerTrackChoice(
    val id: String,
    val label: String,
    val selected: Boolean,
)

/**
 * Active download status rendered inside the player's download sheet.
 */
data class PlayerDownloadStatus(
    val jobId: String,
    val state: String,
    val progress: Float,
    val message: String,
)

/**
 * Renders the active modal sheet (Quality, Speed, Tracks, or Download) over the player.
 */
@Composable
fun NovaPlayerSheetHost(
    sheetKind: PlayerSheetKind,
    qualities: List<PlayerQualityOption>,
    selectedQualityId: String?,
    adaptiveAutoSelected: Boolean,
    hasAdaptiveTracks: Boolean,
    currentSpeed: Float,
    audioTracks: List<PlayerTrackChoice>,
    subtitleTracks: List<PlayerTrackChoice>,
    downloadStatus: PlayerDownloadStatus?,
    onSelectAutoQuality: () -> Unit,
    onSelectQuality: (PlayerQualityOption) -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onSelectAudioTrack: (PlayerTrackChoice) -> Unit,
    onSelectSubtitleTrack: (PlayerTrackChoice?) -> Unit,
    onStartDownload: (PlayerQualityOption?, Boolean) -> Unit,
    onCancelDownload: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (sheetKind == PlayerSheetKind.NONE) return
    val backdropInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0x88000000))
            .clickable(interactionSource = backdropInteraction, indication = null) { onDismiss() },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 500.dp)
                .fillMaxWidth()
                .padding(12.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(SheetBg)
                .border(1.dp, SheetBorder, RoundedCornerShape(18.dp))
                .clickable(interactionSource = cardInteraction, indication = null) {}
                .padding(16.dp),
        ) {
            SheetHeader(title = sheetTitle(sheetKind), onDismiss = onDismiss)
            Spacer(modifier = Modifier.height(10.dp))
            Box(modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                when (sheetKind) {
                    PlayerSheetKind.QUALITY -> QualitySheetContent(
                        qualities = qualities,
                        selectedId = selectedQualityId,
                        adaptiveAutoSelected = adaptiveAutoSelected,
                        hasAdaptiveTracks = hasAdaptiveTracks,
                        onSelectAuto = {
                            onSelectAutoQuality()
                            onDismiss()
                        },
                        onSelect = {
                            onSelectQuality(it)
                            onDismiss()
                        },
                    )
                    PlayerSheetKind.SPEED -> SpeedSheetContent(
                        currentSpeed = currentSpeed,
                        onSelect = {
                            onSelectSpeed(it)
                            onDismiss()
                        },
                    )
                    PlayerSheetKind.TRACKS -> TracksSheetContent(
                        audioTracks = audioTracks,
                        subtitleTracks = subtitleTracks,
                        onSelectAudio = {
                            onSelectAudioTrack(it)
                            onDismiss()
                        },
                        onSelectSubtitle = {
                            onSelectSubtitleTrack(it)
                            onDismiss()
                        },
                    )
                    PlayerSheetKind.DOWNLOAD -> DownloadSheetContent(
                        qualities = qualities,
                        downloadStatus = downloadStatus,
                        onDownload = onStartDownload,
                        onCancel = onCancelDownload,
                    )
                    PlayerSheetKind.NONE -> Unit
                }
            }
        }
    }
}

private fun sheetTitle(kind: PlayerSheetKind): String = when (kind) {
    PlayerSheetKind.QUALITY -> "Video Quality"
    PlayerSheetKind.SPEED -> "Playback Speed"
    PlayerSheetKind.TRACKS -> "Audio & Subtitles"
    PlayerSheetKind.DOWNLOAD -> "Download Video"
    PlayerSheetKind.NONE -> ""
}

@Composable
private fun SheetHeader(title: String, onDismiss: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            color = TextPrimary,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = "Close",
                tint = TextSecondary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun QualitySheetContent(
    qualities: List<PlayerQualityOption>,
    selectedId: String?,
    adaptiveAutoSelected: Boolean,
    hasAdaptiveTracks: Boolean,
    onSelectAuto: () -> Unit,
    onSelect: (PlayerQualityOption) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (hasAdaptiveTracks) {
            SelectableRow(
                label = "Auto (Adaptive)",
                detail = "Adjusts to your connection",
                selected = adaptiveAutoSelected,
                onClick = onSelectAuto,
            )
        }
        if (qualities.isEmpty() && !hasAdaptiveTracks) {
            Text(
                text = "Default stream quality",
                color = TextSecondary,
                fontSize = 13.sp,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        } else {
            qualities.forEach { q ->
                val isSelected = !adaptiveAutoSelected && q.id == selectedId
                SelectableRow(
                    label = q.label,
                    detail = q.subLabel,
                    selected = isSelected,
                    onClick = { onSelect(q) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeedSheetContent(
    currentSpeed: Float,
    onSelect: (Float) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SPEED_CHOICES.forEach { speed ->
            val selected = kotlin.math.abs(currentSpeed - speed) < 0.01f
            val text = if (speed == 1.0f) "1.0x (Normal)" else "${speed}x"
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) AccentBg else RowBg)
                    .border(
                        width = 1.dp,
                        color = if (selected) AccentColor else Color.Transparent,
                        shape = RoundedCornerShape(10.dp),
                    )
                    .clickable { onSelect(speed) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    text = text,
                    color = if (selected) AccentColor else TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
private fun TracksSheetContent(
    audioTracks: List<PlayerTrackChoice>,
    subtitleTracks: List<PlayerTrackChoice>,
    onSelectAudio: (PlayerTrackChoice) -> Unit,
    onSelectSubtitle: (PlayerTrackChoice?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (subtitleTracks.isNotEmpty()) {
            Text(text = "Subtitles", color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            val noneSelected = subtitleTracks.none { it.selected }
            SelectableRow(
                label = "Off",
                detail = "",
                selected = noneSelected,
                onClick = { onSelectSubtitle(null) },
            )
            subtitleTracks.forEach { sub ->
                SelectableRow(
                    label = sub.label,
                    detail = "",
                    selected = sub.selected,
                    onClick = { onSelectSubtitle(sub) },
                )
            }
        }
        if (audioTracks.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(text = "Audio Track", color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            audioTracks.forEach { audio ->
                SelectableRow(
                    label = audio.label,
                    detail = "",
                    selected = audio.selected,
                    onClick = { onSelectAudio(audio) },
                )
            }
        }
        if (subtitleTracks.isEmpty() && audioTracks.isEmpty()) {
            Text(
                text = "No alternate audio or subtitle tracks found.",
                color = TextSecondary,
                fontSize = 13.sp,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun DownloadSheetContent(
    qualities: List<PlayerQualityOption>,
    downloadStatus: PlayerDownloadStatus?,
    onDownload: (PlayerQualityOption?, Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (downloadStatus != null) {
            DownloadProgressCard(status = downloadStatus, onCancel = onCancel)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { onDownload(qualities.firstOrNull { !it.isAudioOnly }, false) },
                colors = ButtonDefaults.buttonColors(containerColor = AccentColor, contentColor = Color.Black),
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.nova_ic_player_download),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(text = "Best MP4", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            OutlinedButton(
                onClick = { onDownload(null, true) },
                modifier = Modifier.weight(1f),
            ) {
                Text(text = "Audio (MP3)", color = TextPrimary, fontSize = 13.sp)
            }
        }
        val videoChoices = qualities.filter { !it.isAudioOnly }.distinctBy { it.label }
        if (videoChoices.isNotEmpty()) {
            Text(text = "Choose quality", color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            videoChoices.forEach { q ->
                SelectableRow(
                    label = q.label,
                    detail = q.subLabel,
                    selected = false,
                    onClick = { onDownload(q, false) },
                )
            }
        }
    }
}

@Composable
private fun DownloadProgressCard(status: PlayerDownloadStatus, onCancel: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(RowBg)
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = status.message,
                color = TextPrimary,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (status.state == "running" || status.state == "starting") {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Cancel",
                    color = Color(0xFFFF8F9F),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable { onCancel() }.padding(4.dp),
                )
            }
        }
        if (status.state == "running" && status.progress > 0f) {
            Spacer(modifier = Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { status.progress.coerceIn(0f, 1f) },
                color = AccentColor,
                trackColor = Color(0x33FFFFFF),
                modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
            )
        }
    }
}

@Composable
private fun SelectableRow(
    label: String,
    detail: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(if (selected) AccentBg else RowBg)
            .border(
                width = 1.dp,
                color = if (selected) AccentColor else Color.Transparent,
                shape = RoundedCornerShape(11.dp),
            )
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                color = if (selected) AccentColor else TextPrimary,
                fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            )
            if (detail.isNotEmpty()) {
                Text(text = detail, color = TextSecondary, fontSize = 11.sp)
            }
        }
        if (selected) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = "Selected",
                tint = AccentColor,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
