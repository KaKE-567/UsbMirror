package com.usbmirror.mirror

import android.content.Context
import android.view.Surface
import com.usbmirror.adb.AdbClient
import com.usbmirror.adb.AdbCrypto
import com.usbmirror.adb.AdbSyncClient
import com.usbmirror.stream.AudioStreamPlayer
import com.usbmirror.stream.VideoStreamDecoder
import com.usbmirror.usb.UsbDeviceMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
 * Coordinates the USB OTG -> ADB -> Server Push -> Video & Audio Decode lifecycle off the main thread.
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
    private var activeClient: AdbClient? = null
    private var audioPlayer: AudioStreamPlayer? = null

    fun start(deviceId: Int, surface: Surface, settings: MirrorSettings) {
        stop()
        activeJob = scope.launch {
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
                val serverCmd = buildString {
                    append("CLASSPATH=").append(REMOTE_SERVER_PATH)
                    append(" app_process / com.usbmirror.server.MirrorServer")
                    append(" --max-size=").append(settings.resolutionCap.maxPixels)
                    append(" --bit-rate=").append(settings.bitRateBps)
                    append(" --max-fps=").append(settings.maxFps)
                    append(" --codec=").append(settings.codec.cliArg)
                    append(" --audio=").append(settings.audioEnabled)
                }
                val shellStream = client.openStream("shell:$serverCmd")

                // Wait for USBMIRROR_READY on server stdout
                val readyBuffer = StringBuilder()
                val startWaitMs = System.currentTimeMillis()
                while (System.currentTimeMillis() - startWaitMs < 8_000L) {
                    val chunk = shellStream.readChunk() ?: throw IOException("Mirror server exited before ready")
                    readyBuffer.append(chunk.toString(Charsets.UTF_8))
                    if (readyBuffer.contains("USBMIRROR_READY")) {
                        break
                    }
                }
                if (!readyBuffer.contains("USBMIRROR_READY")) {
                    throw IOException("Timed out waiting for mirror server: $readyBuffer")
                }

                // Keep shellStream open and drain output for the duration of the session
                val shellDrainJob = launch {
                    while (true) {
                        shellStream.readChunk() ?: break
                    }
                }

                // Small settle delay for LocalServerSocket accept readiness
                delay(50L)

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
                )

                val player = AudioStreamPlayer { status ->
                    audioStatus = status
                    publishStreaming()
                }.also {
                    it.setMuted(_isMuted.value)
                    audioPlayer = it
                }

                val videoTask = async(Dispatchers.IO) {
                    videoStream.asBlockingInputStream().use { decoder.run(it) }
                }
                val audioTask = if (audioStream != null) {
                    async(Dispatchers.IO) {
                        audioStream.asBlockingInputStream().use { player.run(it) }
                    }
                } else {
                    null
                }

                listOfNotNull(videoTask, audioTask).awaitAll()
                shellDrainJob.cancel()
                runCatching { shellStream.closeAsync() }
                _state.value = MirrorSessionState.Idle
            } catch (_: CancellationException) {
                _state.value = MirrorSessionState.Idle
            } catch (t: Throwable) {
                _state.value = MirrorSessionState.Error(t.message ?: "Mirroring stopped unexpectedly")
            } finally {
                audioPlayer = null
                activeClient = null
                runCatching { client?.close() }
            }
        }
    }

    fun toggleMute() {
        val next = !_isMuted.value
        _isMuted.value = next
        audioPlayer?.setMuted(next)
    }

    fun stop() {
        activeJob?.cancel()
        activeJob = null
        runCatching { activeClient?.close() }
        activeClient = null
        audioPlayer = null
        _state.value = MirrorSessionState.Idle
    }

    companion object {
        private const val SERVER_ASSET_NAME = "mirror-server.jar"
        private const val REMOTE_SERVER_PATH = "/data/local/tmp/mirror-server.jar"
    }
}
