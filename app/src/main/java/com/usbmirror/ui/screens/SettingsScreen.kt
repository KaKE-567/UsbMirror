package com.usbmirror.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.usbmirror.mirror.MirrorSettings
import com.usbmirror.mirror.ResolutionCap
import com.usbmirror.mirror.VideoCodecOption

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: MirrorSettings,
    onSelectResolution: (ResolutionCap) -> Unit,
    onSelectBitRateMbps: (Int) -> Unit,
    onSelectMaxFps: (Int) -> Unit,
    onSelectCodec: (VideoCodecOption) -> Unit,
    onToggleAudio: (Boolean) -> Unit,
    onToggleAudioDup: (Boolean) -> Unit,
    onToggleKeepScreenOn: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Stream Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        val layoutDirection = LocalLayoutDirection.current
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .consumeWindowInsets(innerPadding),
            contentPadding = PaddingValues(
                start = innerPadding.calculateStartPadding(layoutDirection) + 16.dp,
                end = innerPadding.calculateEndPadding(layoutDirection) + 16.dp,
                top = innerPadding.calculateTopPadding() + 12.dp,
                bottom = innerPadding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item(key = "resolution", contentType = "chip_group") {
                SettingChipGroup(
                    title = "Max Resolution",
                    subtitle = "Caps the longest edge while preserving aspect ratio",
                ) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (cap in ResolutionCap.entries) {
                            FilterChip(
                                selected = settings.resolutionCap == cap,
                                onClick = { onSelectResolution(cap) },
                                label = { Text(cap.label) },
                            )
                        }
                    }
                }
            }

            item(key = "bitrate", contentType = "chip_group") {
                SettingChipGroup(
                    title = "Video Bitrate",
                    subtitle = "Native automatically matches your phone's resolution and refresh rate",
                ) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (mbps in listOf(0, 4, 8, 12, 16)) {
                            FilterChip(
                                selected = settings.bitRateMbps == mbps,
                                onClick = { onSelectBitRateMbps(mbps) },
                                label = { Text(if (mbps == 0) "Native" else "$mbps Mbps") },
                            )
                        }
                    }
                }
            }

            item(key = "fps", contentType = "chip_group") {
                SettingChipGroup(
                    title = "Target Frame Rate",
                    subtitle = "Native uses the second phone's full display refresh rate",
                ) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (fps in listOf(0, 30, 60, 120)) {
                            FilterChip(
                                selected = settings.maxFps == fps,
                                onClick = { onSelectMaxFps(fps) },
                                label = { Text(if (fps == 0) "Native" else "$fps fps") },
                            )
                        }
                    }
                }
            }

            item(key = "codec", contentType = "chip_group") {
                SettingChipGroup(
                    title = "Video Codec",
                    subtitle = "H.264 is most compatible; H.265 saves bandwidth if supported",
                ) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (codec in VideoCodecOption.entries) {
                            FilterChip(
                                selected = settings.codec == codec,
                                onClick = { onSelectCodec(codec) },
                                label = { Text(codec.label) },
                            )
                        }
                    }
                }
            }

            item(key = "audio", contentType = "switch_row") {
                SettingSwitchRow(
                    title = "Mirror Device Audio",
                    subtitle = "Streams AAC audio over USB (requires Android 11+ on target phone)",
                    checked = settings.audioEnabled,
                    onCheckedChange = onToggleAudio,
                )
            }

            item(key = "audio_dup", contentType = "switch_row") {
                SettingSwitchRow(
                    title = "Play Audio on Both Devices",
                    subtitle = "Keeps sound playing on the second phone too (Android 13+; falls back to exclusive capture on older Android)",
                    checked = settings.audioDup,
                    enabled = settings.audioEnabled,
                    onCheckedChange = onToggleAudioDup,
                )
            }

            item(key = "awake", contentType = "switch_row") {
                SettingSwitchRow(
                    title = "Keep Screen Awake",
                    subtitle = "Prevents this phone's screen from dimming while mirroring",
                    checked = settings.keepScreenOn,
                    onCheckedChange = onToggleKeepScreenOn,
                )
            }
        }
    }
}

@Composable
private fun SettingChipGroup(
    title: String,
    subtitle: String,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        content()
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 16.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
    }
}
