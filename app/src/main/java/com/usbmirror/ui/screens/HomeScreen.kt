package com.usbmirror.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.usbmirror.mirror.MirrorSettings
import com.usbmirror.usb.AdbUsbDeviceInfo

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    isUsbHostSupported: Boolean,
    devices: List<AdbUsbDeviceInfo>,
    deniedDeviceId: Int?,
    settings: MirrorSettings,
    widthSizeClass: WindowWidthSizeClass,
    onRefresh: () -> Unit,
    onRequestPermission: (Int) -> Unit,
    onStartMirror: (AdbUsbDeviceInfo) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val isWide = widthSizeClass != WindowWidthSizeClass.Compact

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "UsbMirror",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "USB Debugging Screen & Audio Cast",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Scan USB devices")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Stream settings")
                    }
                },
            )
        },
    ) { innerPadding ->
        if (isWide) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                DeviceListPane(
                    modifier = Modifier.weight(1.2f),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    isUsbHostSupported = isUsbHostSupported,
                    devices = devices,
                    deniedDeviceId = deniedDeviceId,
                    onRefresh = onRefresh,
                    onRequestPermission = onRequestPermission,
                    onStartMirror = onStartMirror,
                )
                Column(
                    modifier = Modifier.weight(0.8f),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    StreamProfileCard(settings = settings, onOpenSettings = onOpenSettings)
                    SetupGuideCard()
                }
            }
        } else {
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
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                item(key = "profile", contentType = "profile_card") {
                    StreamProfileCard(settings = settings, onOpenSettings = onOpenSettings)
                }

                if (!isUsbHostSupported) {
                    item(key = "no_usb_host", contentType = "warning_card") {
                        UsbHostUnsupportedCard()
                    }
                } else if (devices.isEmpty()) {
                    item(key = "empty_devices", contentType = "empty_card") {
                        NoDeviceConnectedCard(onRefresh = onRefresh)
                    }
                } else {
                    item(key = "devices_header", contentType = "section_header") {
                        Text(
                            text = "Connected ADB Devices (${devices.size})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    items(
                        items = devices,
                        key = { it.deviceId },
                        contentType = { "usb_device" },
                    ) { device ->
                        DeviceCard(
                            device = device,
                            wasDenied = deniedDeviceId == device.deviceId,
                            onRequestPermission = { onRequestPermission(device.deviceId) },
                            onStartMirror = { onStartMirror(device) },
                        )
                    }
                }

                item(key = "guide", contentType = "guide_card") {
                    SetupGuideCard()
                }
            }
        }
    }
}

@Composable
private fun DeviceListPane(
    modifier: Modifier,
    contentPadding: PaddingValues,
    isUsbHostSupported: Boolean,
    devices: List<AdbUsbDeviceInfo>,
    deniedDeviceId: Int?,
    onRefresh: () -> Unit,
    onRequestPermission: (Int) -> Unit,
    onStartMirror: (AdbUsbDeviceInfo) -> Unit,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!isUsbHostSupported) {
            item(key = "no_usb_host", contentType = "warning_card") {
                UsbHostUnsupportedCard()
            }
        } else if (devices.isEmpty()) {
            item(key = "empty_devices", contentType = "empty_card") {
                NoDeviceConnectedCard(onRefresh = onRefresh)
            }
        } else {
            item(key = "devices_header", contentType = "section_header") {
                Text(
                    text = "Connected ADB Devices (${devices.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            items(
                items = devices,
                key = { it.deviceId },
                contentType = { "usb_device" },
            ) { device ->
                DeviceCard(
                    device = device,
                    wasDenied = deniedDeviceId == device.deviceId,
                    onRequestPermission = { onRequestPermission(device.deviceId) },
                    onStartMirror = { onStartMirror(device) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StreamProfileCard(
    settings: MirrorSettings,
    onOpenSettings: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Stream Quality",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                FilledTonalButton(onClick = onOpenSettings) {
                    Text("Tune")
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AssistChip(
                    onClick = onOpenSettings,
                    label = { Text("${settings.resolutionCap.label} · ${settings.maxFps}fps") },
                )
                AssistChip(
                    onClick = onOpenSettings,
                    label = { Text("${settings.bitRateMbps} Mbps · ${settings.codec.cliArg.uppercase()}") },
                )
                AssistChip(
                    onClick = onOpenSettings,
                    leadingIcon = {
                        Icon(
                            Icons.AutoMirrored.Rounded.VolumeUp,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    label = { Text(if (settings.audioEnabled) "Audio On" else "Muted") },
                )
            }
        }
    }
}

@Composable
private fun DeviceCard(
    device: AdbUsbDeviceInfo,
    wasDenied: Boolean,
    onRequestPermission: () -> Unit,
    onStartMirror: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Smartphone,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(32.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${device.manufacturerName} ${device.productName}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "VID ${device.vendorId.toString(16).uppercase()} · PID ${device.productId.toString(16).uppercase()} · ${device.deviceName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (wasDenied) {
                Text(
                    text = "USB permission was denied. Tap Grant USB Access and accept the system dialog.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                if (device.hasPermission) {
                    Button(onClick = onStartMirror) {
                        Icon(Icons.Rounded.Cast, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Mirror Screen")
                    }
                } else {
                    FilledTonalButton(onClick = onRequestPermission) {
                        Icon(Icons.Rounded.Usb, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Grant USB Access")
                    }
                }
            }
        }
    }
}

@Composable
private fun NoDeviceConnectedCard(onRefresh: () -> Unit) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Usb,
                    contentDescription = null,
                    modifier = Modifier.size(40.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "No USB Debugging Device Found",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Connect the second Android phone with a USB-C / OTG cable and ensure USB Debugging is enabled.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                FilledTonalButton(onClick = onRefresh) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Scan Again")
                }
            }
        }
    }
}

@Composable
private fun UsbHostUnsupportedCard() {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
            Text(
                text = "This device does not report USB Host (OTG) support, which is required to connect to a second phone over USB.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun SetupGuideCard() {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Quick Setup",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "1. On the second phone, open Developer Options and enable USB Debugging.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "2. Connect both phones using a USB-C to USB-C (or OTG) data cable.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "3. Grant USB Host permission here, then tap Allow on the second phone's RSA debugging prompt.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "Note: Audio forwarding requires Android 11+ on the second phone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
