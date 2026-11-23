package com.setholson.journal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.lightClickable
import java.util.Locale

enum class VoiceRecorderPhase {
    PERMISSION_REQUIRED,
    READY,
    RECORDING,
    REVIEW,
}

internal fun formatAudioTime(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L)
    return String.format(Locale.US, "%d:%02d", totalSec / 60L, totalSec % 60L)
}

@Composable
internal fun VoiceMemoRow(
    index: Int,
    isActive: Boolean,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    isTranscribing: Boolean,
    onTogglePlay: () -> Unit,
    onTranscribe: () -> Unit,
    onRemove: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    val bg = LightThemeTokens.colors.background

    Column(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, content.copy(alpha = if (isActive) 0.75f else 0.35f), RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            LightText(
                text = "Voice Memo ${index + 1}",
                variant = LightTextVariant.Detail,
            )
            if (isActive && (durationMs > 0L || positionMs > 0L)) {
                Text(
                    text = if (durationMs > 0L) {
                        "${formatAudioTime(positionMs)} / ${formatAudioTime(durationMs)}"
                    } else {
                        formatAudioTime(positionMs)
                    },
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = content.copy(alpha = 0.75f),
                )
            }
        }

        Spacer(modifier = Modifier.height(7.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .background(if (isActive && isPlaying) content else bg, RoundedCornerShape(4.dp))
                    .border(1.dp, content.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
                    .lightClickable(onClick = onTogglePlay)
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (isActive && isPlaying) "Pause" else "Play",
                    fontSize = 12.sp,
                    fontWeight = if (isActive && isPlaying) FontWeight.Bold else FontWeight.Normal,
                    color = if (isActive && isPlaying) bg else content,
                )
            }

            Box(
                modifier = Modifier
                    .weight(1.2f)
                    .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                    .lightClickable(onClick = { if (!isTranscribing) onTranscribe() })
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (isTranscribing) "Transcribing…" else "Transcribe",
                    fontSize = 12.sp,
                    color = content.copy(alpha = if (isTranscribing) 0.6f else 1f),
                )
            }

            if (onRemove != null) {
                Box(
                    modifier = Modifier
                        .border(1.dp, content.copy(alpha = 0.35f), RoundedCornerShape(4.dp))
                        .lightClickable(onClick = onRemove)
                        .padding(horizontal = 9.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "×",
                        fontSize = 13.sp,
                        color = content.copy(alpha = 0.8f),
                    )
                }
            }
        }
    }
}

@Composable
internal fun VoiceRecorderOverlay(
    phase: VoiceRecorderPhase,
    elapsedMs: Long,
    reviewPositionMs: Long,
    reviewDurationMs: Long,
    reviewPlaying: Boolean,
    error: String?,
    onRequestPermission: () -> Unit,
    onStartRecord: () -> Unit,
    onStopRecord: () -> Unit,
    onToggleReviewPlay: () -> Unit,
    onDiscard: () -> Unit,
    onSave: () -> Unit,
    onSaveAndTranscribe: () -> Unit,
    onClose: () -> Unit,
) {
    val content = LightThemeTokens.colors.content
    val bg = LightThemeTokens.colors.background

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bg)
            .padding(16.dp),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                LightText(text = "Voice Memo", variant = LightTextVariant.Subheading)
                Box(
                    modifier = Modifier
                        .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                        .lightClickable(onClick = onClose)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    LightText(text = "Cancel", variant = LightTextVariant.Detail)
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    when (phase) {
                        VoiceRecorderPhase.PERMISSION_REQUIRED -> {
                            LightText(
                                text = "Microphone access required",
                                variant = LightTextVariant.Paragraph,
                            )
                        }
                        VoiceRecorderPhase.READY -> {
                            Text(
                                text = "0:00",
                                fontSize = 52.sp,
                                fontWeight = FontWeight.Light,
                                fontFamily = FontFamily.Monospace,
                                color = content,
                            )
                            if (!error.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(8.dp))
                                LightText(text = error, variant = LightTextVariant.Detail, lighten = true)
                            }
                        }
                        VoiceRecorderPhase.RECORDING -> {
                            LightText(text = "RECORDING", variant = LightTextVariant.Detail, lighten = true)
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = formatAudioTime(elapsedMs),
                                fontSize = 54.sp,
                                fontWeight = FontWeight.Light,
                                fontFamily = FontFamily.Monospace,
                                color = content,
                            )
                        }
                        VoiceRecorderPhase.REVIEW -> {
                            LightText(text = "REVIEW", variant = LightTextVariant.Detail, lighten = true)
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "${formatAudioTime(reviewPositionMs)} / ${formatAudioTime(reviewDurationMs.coerceAtLeast(elapsedMs))}",
                                fontSize = 30.sp,
                                fontWeight = FontWeight.Light,
                                fontFamily = FontFamily.Monospace,
                                color = content,
                            )
                        }
                    }
                }
            }

            when (phase) {
                VoiceRecorderPhase.PERMISSION_REQUIRED -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(content, RoundedCornerShape(6.dp))
                            .lightClickable(onClick = onRequestPermission)
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = "Allow Microphone", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = bg)
                    }
                }
                VoiceRecorderPhase.READY -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(content, RoundedCornerShape(6.dp))
                            .lightClickable(onClick = onStartRecord)
                            .padding(vertical = 13.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = "Record", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = bg)
                    }
                }
                VoiceRecorderPhase.RECORDING -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(content, RoundedCornerShape(6.dp))
                            .lightClickable(onClick = onStopRecord)
                            .padding(vertical = 13.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = "Stop", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = bg)
                    }
                }
                VoiceRecorderPhase.REVIEW -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .border(1.dp, content.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                                .lightClickable(onClick = onDiscard)
                                .padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            LightText(text = "Discard", variant = LightTextVariant.Detail)
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .border(1.dp, content.copy(alpha = 0.75f), RoundedCornerShape(6.dp))
                                .lightClickable(onClick = onToggleReviewPlay)
                                .padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            LightText(text = if (reviewPlaying) "Pause" else "Play", variant = LightTextVariant.Detail)
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .border(1.dp, content.copy(alpha = 0.75f), RoundedCornerShape(6.dp))
                                .lightClickable(onClick = onSave)
                                .padding(vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            LightText(text = "Attach", variant = LightTextVariant.Detail)
                        }
                        Box(
                            modifier = Modifier
                                .weight(1.3f)
                                .background(content, RoundedCornerShape(6.dp))
                                .lightClickable(onClick = onSaveAndTranscribe)
                                .padding(vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Attach & Transcribe",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = bg,
                            )
                        }
                    }
                }
            }
        }
    }
}
