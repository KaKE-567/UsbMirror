package com.usbmirror.mirror

import android.content.Context
import android.util.Log
import android.view.Surface
import com.usbmirror.adb.AdbClient
import com.usbmirror.adb.AdbCrypto
import com.usbmirror.adb.AdbSyncClient
import com.usbmirror.stream.AudioStreamPlayer
import com.usbmirror.stream.VideoStreamDecoder
import com.usbmirror.usb.AdbUsbDeviceInfo
import com.usbmirror.usb.UsbDeviceMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

sealed interface MirrorSessionState {
    data object Idle : MirrorSessionState
    data class Connecting(val step: String) : MirrorSessionState
    data object AwaitingRsaApproval : MirrorSessionState
    data class Streaming(
        val width: Int,
        val height: Int,
        val fps: Int,
        val audioStatus: AudioStreamPlayer.AudioStatus,
    ) : MirrorSessionState
    data class Error(val message: String) : MirrorSessionState
}

/**
 * Coordinates USB OTG -> ADB -> Server Push -> Video & Audio Decode lifecycle off the main thread,
 * with automatic reconnection if the target phone transiently re-enumerates USB.
 */
class MirrorSessionController(
    private val appContext: Context,
    private val usbMonitor: UsbDeviceMonitor,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<MirrorSessionState>(MirrorSessionState.Idle)
    val state: StateFlow<MirrorSessionState> = _state.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    private var activeJob: Job? = null

    @Volatile
    private var activeClient: AdbClient? = null

    @Volatile
    private var audioPlayer: AudioStreamPlayer? = null

    @Volatile
    private var userStopped = false

    fun start(deviceId: Int, surface: Surface, settings: MirrorSettings) {
        stop()
        userStopped = false
        val initialInfo = usbMonitor.findDeviceInfo(deviceId)

        activeJob = scope.launch {
            var currentDeviceId = deviceId
            val vendorId = initialInfo?.vendorId ?: 0
            val productId = initialInfo?.productId ?: 0
            val serialNumber = initialInfo?.serialNumber
            var attempts = 0

            while (!userStopped) {
                var hadVideoFrames = false
                try {
                    runSingleSession(
                        deviceId = currentDeviceId,
                        surface = surface,
                        settings = settings,
                        onFirstVideoPacket = { hadVideoFrames = true },
                    )
                    // Clean exit (e.g., server exited without error)
                    if (!userStopped) {
                        _state.value = MirrorSessionState.Error("Mirror session ended by target device.")
                    }
                    break
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    Log.w(TAG, "Mirror session interrupted (attempt=${attempts + 1}): ${t.message}", t)
                    if (userStopped) break

                    // If we lost USB (e.g. target device re-enumerated USB gadget), wait briefly & auto-reconnect
                    if (attempts < MAX_RECONNECT_ATTEMPTS && vendorId != 0 && surface.isValid) {
                        attempts++
                        _state.value = MirrorSessionState.Connecting("USB disconnected — reconnecting ($attempts/$MAX_RECONNECT_ATTEMPTS)…")
                        if (!hadVideoFrames) {
                            // Brief backoff so stale USB gadget handles finish tearing down before retry
                            delay(RECONNECT_SETTLE_DELAY_MS)
                        }
                        val reattached = awaitMatchingDevice(
                            preferredDeviceId = currentDeviceId,
                            avoidDeviceId = if (!hadVideoFrames) currentDeviceId else null,
                            vendorId = vendorId,
                            productId = productId,
                            serialNumber = serialNumber,
                        )
                        if (reattached != null) {
                            currentDeviceId = reattached.deviceId
                            if (hadVideoFrames) {
                                // Reset retry budget if stream was previously healthy
                                attempts = 0
                            }
                            continue
                        }
                    }

                    _state.value = MirrorSessionState.Error(
                        t.message ?: "Mirroring stopped unexpectedly"
                    )
                    break
                }
            }
        }
    }

    private suspend fun awaitMatchingDevice(
        preferredDeviceId: Int,
        avoidDeviceId: Int?,
        vendorId: Int,
        productId: Int,
        serialNumber: String?,
    ): AdbUsbDeviceInfo? {
        val startMs = System.currentTimeMillis()
        var deadlineMs = startMs + RECONNECT_DISCOVERY_TIMEOUT_MS
        var permissionRequestedForId: Int? = null

        while (System.currentTimeMillis() < deadlineMs && !userStopped) {
            val match = usbMonitor.findMatchingDevice(
                preferredDeviceId = preferredDeviceId,
                vendorId = vendorId,
                productId = productId,
                serialNumber = serialNumber,
            )
            if (match != null) {
                val waitingForFreshId = avoidDeviceId != null &&
                    match.deviceId == avoidDeviceId &&
                    (System.currentTimeMillis() - startMs) < RECONNECT_PREFER_NEW_ID_MS
                if (!waitingForFreshId) {
                    if (match.hasPermission) {
                        Log.d(TAG, "Re-acquired matching USB device id=${match.deviceId}")
                        return match
                    }
                    if (permissionRequestedForId != match.deviceId) {
                        permissionRequestedForId = match.deviceId
                        deadlineMs = maxOf(
                            deadlineMs,
                            System.currentTimeMillis() + RECONNECT_PERMISSION_GRACE_MS,
                        )
                        _state.value = MirrorSessionState.Connecting("Waiting for USB permission…")
                        usbMonitor.requestPermission(match.deviceId)
                    }
                }
            }
            delay(200L)
        }
        return null
    }

    private suspend fun runSingleSession(
        deviceId: Int,
        surface: Surface,
        settings: MirrorSettings,
        onFirstVideoPacket: () -> Unit,
    ) = coroutineScope {
        var client: AdbClient? = null
        try {
            _state.value = MirrorSessionState.Connecting("Opening USB ADB interface…")
            val transport = usbMonitor.openTransport(deviceId)
            val crypto = AdbCrypto.loadOrCreate(File(appContext.filesDir, "adb_keys"))
            client = AdbClient(transport, crypto)
            activeClient = client

            val authWatcher = launch {
                client.authState.collectLatest { auth ->
                    if (auth == AdbClient.AuthState.AWAITING_DEVICE_APPROVAL) {
                        _state.value = MirrorSessionState.AwaitingRsaApproval
                    }
                }
            }

            _state.value = MirrorSessionState.Connecting("Authenticating ADB session…")
            client.connect()
            authWatcher.cancel()

            _state.value = MirrorSessionState.Connecting("Pushing capture server…")
            appContext.assets.open(SERVER_ASSET_NAME).use { assetStream ->
                AdbSyncClient.pushFile(
                    client = client,
                    source = assetStream,
                    remotePath = REMOTE_SERVER_PATH,
                )
            }

            _state.value = MirrorSessionState.Connecting("Starting mirror server…")
            val requestedMax = settings.resolutionCap.maxPixels
            val hwPortraitCap = VideoStreamDecoder.maxHardwareSupportedPortraitSize(settings.codec.mimeType)
            val effectiveMaxSize = when {
                requestedMax == 0 && hwPortraitCap != null -> hwPortraitCap
                requestedMax > 0 && hwPortraitCap != null -> minOf(requestedMax, hwPortraitCap)
                else -> requestedMax
            }
            if (effectiveMaxSize != requestedMax) {
                Log.i(
                    TAG,
                    "Clamping server max-size from $requestedMax to $effectiveMaxSize for host hardware decoder",
                )
            }
            val serverCmd = buildString {
                append("pkill -f '[c]om.usbmirror.server.MirrorServer' >/dev/null 2>&1 || true; ")
                append("CLASSPATH=").append(REMOTE_SERVER_PATH)
                append(" exec app_process / com.usbmirror\"\".server.MirrorServer")
                append(" --max-size=").append(effectiveMaxSize)
                append(" --bit-rate=").append(settings.bitRateBps)
                append(" --max-fps=").append(settings.maxFps)
                append(" --codec=").append(settings.codec.cliArg)
                append(" --audio=").append(settings.audioEnabled)
                append(" --audio-dup=").append(settings.audioDup)
            }
            val shellStream = client.openStream("shell:$serverCmd")

            val readyBuffer = StringBuilder()
            val startWaitMs = System.currentTimeMillis()
            while (System.currentTimeMillis() - startWaitMs < 8_000L) {
                val chunk = shellStream.readChunk()
                    ?: throw IOException("Mirror server exited before ready: $readyBuffer")
                readyBuffer.append(chunk.toString(Charsets.UTF_8))
                if (readyBuffer.contains("USBMIRROR_READY")) {
                    break
                }
            }
            if (!readyBuffer.contains("USBMIRROR_READY")) {
                throw IOException("Timed out waiting for mirror server: $readyBuffer")
            }

            val serverLog = StringBuilder()
            val shellDrainJob = launch {
                while (true) {
                    val chunk = shellStream.readChunk() ?: break
                    val text = chunk.toString(Charsets.UTF_8)
                    Log.d(TAG, "MirrorServer: $text")
                    synchronized(serverLog) {
                        if (serverLog.length < 4096) {
                            serverLog.append(text)
                        }
                    }
                }
            }

            var videoW = 1080
            var videoH = 1920
            var currentFps = 0
            var audioStatus = if (settings.audioEnabled) {
                AudioStreamPlayer.AudioStatus.CONNECTING
            } else {
                AudioStreamPlayer.AudioStatus.UNAVAILABLE
            }

            fun publishStreaming() {
                _state.value = MirrorSessionState.Streaming(
                    width = videoW,
                    height = videoH,
                    fps = currentFps,
                    audioStatus = audioStatus,
                )
            }

            val videoStream = client.openStream("localabstract:usbmirror_video")
            transport.setIdleReadTimeoutMs(STREAM_IDLE_READ_TIMEOUT_MS)
            val audioStream = if (settings.audioEnabled) {
                runCatching { client.openStream("localabstract:usbmirror_audio") }.getOrNull()
            } else {
                null
            }

            val decoder = VideoStreamDecoder(
                mimeType = settings.codec.mimeType,
                surface = surface,
                onResolutionChanged = { w, h ->
                    videoW = w
                    videoH = h
                    publishStreaming()
                },
                onFpsUpdated = { fps ->
                    currentFps = fps
                    publishStreaming()
                },
                onFirstFrameDecoded = onFirstVideoPacket,
            )

            val player = AudioStreamPlayer { status ->
                audioStatus = status
                publishStreaming()
            }.also {
                it.setMuted(_isMuted.value)
                audioPlayer = it
            }

            val videoTask = async {
                videoStream.asBlockingInputStream().use { decoder.run(it) }
            }
            val audioTask = if (audioStream != null) {
                async {
                    try {
                        audioStream.asBlockingInputStream().use { player.run(it) }
                    } catch (t: Throwable) {
                        // Never allow audio failure to abort the video stream
                        Log.w(TAG, "Audio stream stopped: ${t.message}", t)
                        audioStatus = AudioStreamPlayer.AudioStatus.UNAVAILABLE
                        publishStreaming()
                    }
                }
            } else {
                null
            }

            try {
                videoTask.await()
            } finally {
                audioTask?.cancel()
                shellDrainJob.cancel()
                runCatching { shellStream.closeAsync() }
            }

            val extraLog = synchronized(serverLog) { serverLog.toString().trim() }
            if (extraLog.isNotEmpty()) {
                Log.i(TAG, "Server exited with output: $extraLog")
            }
        } finally {
            audioPlayer = null
            activeClient = null
            runCatching { client?.close() }
        }
    }

    fun toggleMute() {
        val next = !_isMuted.value
        _isMuted.value = next
        audioPlayer?.setMuted(next)
    }

    fun stop() {
        userStopped = true
        activeJob?.cancel()
        activeJob = null
        runCatching { activeClient?.close() }
        activeClient = null
        audioPlayer = null
        _state.value = MirrorSessionState.Idle
    }

    companion object {
        private const val TAG = "UsbMirror"
        private const val SERVER_ASSET_NAME = "mirror-server.jar"
        private const val REMOTE_SERVER_PATH = "/data/local/tmp/mirror-server.jar"
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val RECONNECT_DISCOVERY_TIMEOUT_MS = 10_000L
        private const val RECONNECT_PERMISSION_GRACE_MS = 20_000L
        private const val RECONNECT_SETTLE_DELAY_MS = 650L
        private const val RECONNECT_PREFER_NEW_ID_MS = 2_500L
        private const val STREAM_IDLE_READ_TIMEOUT_MS = 5_000L
    }
}
