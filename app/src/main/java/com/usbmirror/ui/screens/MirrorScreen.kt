package com.usbmirror.ui.screens

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.usbmirror.mirror.MirrorSessionController
import com.usbmirror.mirror.MirrorSessionState
import com.usbmirror.mirror.MirrorSettings
import com.usbmirror.stream.AudioStreamPlayer

@Composable
fun MirrorScreen(
    deviceId: Int,
    deviceName: String,
    settings: MirrorSettings,
    sessionController: MirrorSessionController,
    onBack: () -> Unit,
) {
    val state by sessionController.state.collectAsStateWithLifecycle()
    val isMuted by sessionController.isMuted.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = context as? Activity
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    var showHud by remember { mutableStateOf(true) }
    var isFullscreen by remember { mutableStateOf(false) }
    var activeSurface by remember { mutableStateOf<android.view.Surface?>(null) }

    val hudAlpha by animateFloatAsState(
        targetValue = if (showHud || state !is MirrorSessionState.Streaming) 1f else 0f,
        label = "hudAlpha",
    )

    // Restore unlocked sensor orientation when leaving the mirror screen
    DisposableEffect(activity) {
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // Manage immersive system bars cleanly and restore on leave
    DisposableEffect(isFullscreen) {
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        if (controller != null) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (isFullscreen) {
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    DisposableEffect(deviceId) {
        onDispose {
            sessionController.stop()
        }
    }

    val aspectRatio = when (val s = state) {
        is MirrorSessionState.Streaming -> {
            if (s.width > 0 && s.height > 0) s.width.toFloat() / s.height.toFloat() else 9f / 16f
        }
        else -> 9f / 16f
    }

    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
            ) { showHud = !showHud },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .let { if (isFullscreen) it else it.safeDrawingPadding() },
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                modifier = Modifier
                    .aspectRatio(aspectRatio)
                    .fillMaxSize(),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        keepScreenOn = settings.keepScreenOn
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                activeSurface = holder.surface
                                sessionController.start(deviceId, holder.surface, settings)
                            }

                            override fun surfaceChanged(
                                holder: SurfaceHolder,
                                format: Int,
                                width: Int,
                                height: Int,
                            ) = Unit

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                activeSurface = null
                                sessionController.stop()
                            }
                        })
                    }
                },
                update = { view ->
                    view.keepScreenOn = settings.keepScreenOn
                },
            )
        }

        // Status overlays for connecting / RSA prompt / error
        when (val s = state) {
            is MirrorSessionState.Connecting -> {
                StatusCard(
                    modifier = Modifier.align(Alignment.Center),
                    title = "Connecting to $deviceName",
                    message = s.step,
                    showSpinner = true,
                )
            }
            is MirrorSessionState.AwaitingRsaApproval -> {
                StatusCard(
                    modifier = Modifier.align(Alignment.Center),
                    title = "Authorize USB Debugging",
                    message = "Check the second phone's screen and tap \"Allow\" on the USB debugging RSA dialog.",
                    showSpinner = true,
                )
            }
            is MirrorSessionState.Error -> {
                Card(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "Mirroring Stopped",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = s.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            FilledTonalButton(onClick = onBack) {
                                Text("Back")
                            }
                            Button(
                                onClick = {
                                    val surf = activeSurface
                                    if (surf != null && surf.isValid) {
                                        sessionController.start(deviceId, surf, settings)
                                    }
                                },
                            ) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Retry")
                            }
                        }
                    }
                }
            }
            else -> Unit
        }

        // Floating translucent HUD bar (fade deferred to Draw phase via graphicsLayer)
        Surface(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .safeDrawingPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .graphicsLayer { alpha = hudAlpha },
            shape = RoundedCornerShape(24.dp),
            color = Color(0xCC0F172A),
            contentColor = Color.White,
            tonalElevation = 4.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(
                    onClick = {
                        sessionController.stop()
                        onBack()
                    },
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Disconnect and return",
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(horizontal = 4.dp),
                ) {
                    Text(
                        text = deviceName,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = when (val s = state) {
                        is MirrorSessionState.Streaming -> {
                            val audioLabel = when (s.audioStatus) {
                                AudioStreamPlayer.AudioStatus.ACTIVE -> "Audio"
                                AudioStreamPlayer.AudioStatus.MUTED -> "Muted"
                                AudioStreamPlayer.AudioStatus.CONNECTING -> "Audio…"
                                AudioStreamPlayer.AudioStatus.UNAVAILABLE -> "No audio"
                            }
                            "${s.width}×${s.height} · ${s.fps} fps · $audioLabel"
                        }
                        is MirrorSessionState.Connecting -> s.step
                        is MirrorSessionState.AwaitingRsaApproval -> "Awaiting RSA approval…"
                        else -> "Disconnected"
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFCBD5E1),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (settings.audioEnabled) {
                    IconButton(onClick = { sessionController.toggleMute() }) {
                        Icon(
                            imageVector = if (isMuted) {
                                Icons.AutoMirrored.Rounded.VolumeOff
                            } else {
                                Icons.AutoMirrored.Rounded.VolumeUp
                            },
                            contentDescription = if (isMuted) "Unmute audio" else "Mute audio",
                        )
                    }
                }

                IconButton(
                    onClick = {
                        activity?.requestedOrientation = if (isLandscape) {
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                        } else {
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        }
                    },
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ScreenRotation,
                        contentDescription = if (isLandscape) {
                            "Switch to portrait"
                        } else {
                            "Switch to landscape"
                        },
                    )
                }

                IconButton(onClick = { isFullscreen = !isFullscreen }) {
                    Icon(
                        imageVector = if (isFullscreen) {
                            Icons.Rounded.FullscreenExit
                        } else {
                            Icons.Rounded.Fullscreen
                        },
                        contentDescription = if (isFullscreen) "Exit fullscreen" else "Enter fullscreen",
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusCard(
    modifier: Modifier = Modifier,
    title: String,
    message: String,
    showSpinner: Boolean,
) {
    Card(
        modifier = modifier.padding(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
        ),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (showSpinner) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp))
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
