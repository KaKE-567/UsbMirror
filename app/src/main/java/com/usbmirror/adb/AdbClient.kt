package com.usbmirror.adb

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Abstract byte-level transport for an ADB session (USB bulk endpoints or test mock).
 */
interface AdbByteTransport : AutoCloseable {
    fun readExact(length: Int): ByteArray
    fun writeAll(bytes: ByteArray)
    fun writeFrame(header: ByteArray, payload: ByteArray) {
        writeAll(header)
        if (payload.isNotEmpty()) {
            writeAll(payload)
        }
    }
}

/**
 * Full ADB client over [AdbByteTransport], handling RSA auth handshake and multiplexed streams.
 * Uses dedicated reader and writer loops so USB IN draining never stalls on USB OUT writes.
 */
class AdbClient(
    private val transport: AdbByteTransport,
    private val crypto: AdbCrypto,
) : AutoCloseable {

    enum class AuthState {
        CONNECTING,
        AWAITING_DEVICE_APPROVAL,
        CONNECTED,
        DISCONNECTED,
    }

    private val _authState = MutableStateFlow(AuthState.CONNECTING)
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    @Volatile
    var maxPayloadSize: Int = AdbPacket.DEFAULT_MAX_DATA
        private set

    @Volatile
    var deviceBanner: String = ""
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val outgoingPackets = Channel<AdbPacket>(capacity = Channel.UNLIMITED)
    private val nextLocalId = AtomicInteger(1)
    private val streams = ConcurrentHashMap<Int, AdbStream>()
    private val connectDeferred = CompletableDeferred<Unit>()
    private var readerJob: Job? = null
    private var writerJob: Job? = null
    private var signatureAttempted = false

    suspend fun connect() {
        _authState.value = AuthState.CONNECTING
        writerJob = scope.launch { writeLoop() }
        readerJob = scope.launch { readLoop() }

        val banner = "host::usbmirror\u0000".toByteArray(Charsets.UTF_8)
        sendPacket(
            AdbPacket(
                command = AdbPacket.CMD_CNXN,
                arg0 = AdbPacket.VERSION,
                arg1 = AdbPacket.DEFAULT_MAX_DATA,
                payload = banner,
            )
        )
        connectDeferred.await()
    }

    suspend fun openStream(destination: String): AdbStream {
        val localId = nextLocalId.getAndIncrement()
        val stream = AdbStream(
            localId = localId,
            sendPacket = { sendPacket(it) },
            maxPayloadSize = { maxPayloadSize },
            onCloseLocal = { streams.remove(it) },
        )
        streams[localId] = stream
        sendPacket(
            AdbPacket(
                command = AdbPacket.CMD_OPEN,
                arg0 = localId,
                arg1 = 0,
                payload = "$destination\u0000".toByteArray(Charsets.UTF_8),
            )
        )
        stream.awaitOpen()
        return stream
    }

    suspend fun runShellCommand(command: String): String {
        val stream = openStream("shell:$command")
        return try {
            stream.readAllText()
        } finally {
            stream.closeAsync()
        }
    }

    private fun sendPacket(packet: AdbPacket) {
        val result = outgoingPackets.trySend(packet)
        if (result.isFailure) {
            throw IOException("ADB connection closed while queuing packet")
        }
    }

    private suspend fun writeLoop() {
        try {
            for (packet in outgoingPackets) {
                // FunctionFS adbd expects the 24-byte amessage header and payload as separate bulk transfers
                transport.writeFrame(packet.toHeaderBytes(), packet.payload)
            }
        } catch (t: Throwable) {
            failConnection(t)
        }
    }

    private suspend fun readLoop() {
        try {
            while (true) {
                val headerBytes = transport.readExact(AdbPacket.HEADER_SIZE)
                val header = AdbPacket.parseHeader(headerBytes)
                if (!header.isValidMagic()) {
                    throw IOException("Invalid ADB packet magic: 0x${header.magic.toString(16)}")
                }
                if (header.dataLength < 0) {
                    throw IOException("Invalid ADB packet length: ${header.dataLength}")
                }
                val payload = if (header.dataLength > 0) {
                    transport.readExact(header.dataLength)
                } else {
                    AdbPacket.EMPTY_BYTES
                }

                when (header.command) {
                    AdbPacket.CMD_AUTH -> handleAuth(header.arg0, payload)
                    AdbPacket.CMD_CNXN -> {
                        maxPayloadSize = minOf(
                            maxOf(4096, header.arg1),
                            AdbPacket.DEFAULT_MAX_DATA,
                        )
                        deviceBanner = payload.toString(Charsets.UTF_8).trimEnd('\u0000')
                        _authState.value = AuthState.CONNECTED
                        connectDeferred.complete(Unit)
                    }
                    AdbPacket.CMD_OKAY -> {
                        val stream = streams[header.arg1]
                        if (stream != null) {
                            if (!stream.openDeferred.isCompleted) {
                                stream.onOpenAck(header.arg0)
                            } else {
                                stream.onOkayReceived()
                            }
                        }
                    }
                    AdbPacket.CMD_WRTE -> {
                        val stream = streams[header.arg1]
                        if (stream != null) {
                            stream.onDataReceived(payload)
                            sendPacket(
                                AdbPacket(
                                    command = AdbPacket.CMD_OKAY,
                                    arg0 = stream.localId,
                                    arg1 = header.arg0,
                                )
                            )
                        }
                    }
                    AdbPacket.CMD_CLSE -> {
                        val stream = streams.remove(header.arg1)
                        if (stream != null) {
                            stream.onRemoteClose()
                            runCatching {
                                sendPacket(
                                    AdbPacket(
                                        command = AdbPacket.CMD_CLSE,
                                        arg0 = stream.localId,
                                        arg1 = header.arg0,
                                    )
                                )
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            failConnection(t)
        }
    }

    private fun failConnection(t: Throwable) {
        _authState.value = AuthState.DISCONNECTED
        val err = if (t is IOException) t else IOException("ADB connection failed: ${t.message}", t)
        if (!connectDeferred.isCompleted) {
            connectDeferred.completeExceptionally(err)
        }
        outgoingPackets.close(err)
        streams.values.forEach { it.onRemoteClose(err) }
        streams.clear()
        runCatching { transport.close() }
    }

    private suspend fun handleAuth(authType: Int, payload: ByteArray) {
        if (authType != AdbPacket.AUTH_TOKEN) return
        if (!signatureAttempted) {
            signatureAttempted = true
            val sig = crypto.signToken(payload)
            sendPacket(
                AdbPacket(
                    command = AdbPacket.CMD_AUTH,
                    arg0 = AdbPacket.AUTH_SIGNATURE,
                    arg1 = 0,
                    payload = sig,
                )
            )
        } else {
            _authState.value = AuthState.AWAITING_DEVICE_APPROVAL
            sendPacket(
                AdbPacket(
                    command = AdbPacket.CMD_AUTH,
                    arg0 = AdbPacket.AUTH_RSAPUBLICKEY,
                    arg1 = 0,
                    payload = crypto.getAdbPublicKeyPayload(),
                )
            )
        }
    }

    override fun close() {
        _authState.value = AuthState.DISCONNECTED
        if (!connectDeferred.isCompleted) {
            connectDeferred.completeExceptionally(IOException("ADB client closed"))
        }
        outgoingPackets.close()
        streams.values.forEach { it.close() }
        streams.clear()
        runCatching { transport.close() }
        readerJob?.cancel()
        writerJob?.cancel()
        scope.cancel()
    }
}
