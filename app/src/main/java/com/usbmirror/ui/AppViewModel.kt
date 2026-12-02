package com.usbmirror.ui

import com.usbmirror.mirror.MirrorSettings
import com.usbmirror.mirror.ResolutionCap
import com.usbmirror.mirror.SettingsRepository
import com.usbmirror.mirror.VideoCodecOption
import com.usbmirror.usb.AdbUsbDeviceInfo
import com.usbmirror.usb.UsbDeviceMonitor
import kotlinx.coroutines.flow.StateFlow

interface UsbPort {
    val isUsbHostSupported: Boolean
    val devices: StateFlow<List<AdbUsbDeviceInfo>>
    val lastPermissionDeniedDeviceId: StateFlow<Int?>
    fun refresh()
    fun requestPermission(deviceId: Int)
}

class AndroidUsbPort(
    private val monitor: UsbDeviceMonitor,
) : UsbPort {
    override val isUsbHostSupported: Boolean get() = monitor.isUsbHostSupported
    override val devices: StateFlow<List<AdbUsbDeviceInfo>> = monitor.devices
    override val lastPermissionDeniedDeviceId: StateFlow<Int?> = monitor.lastPermissionDeniedDeviceId
    override fun refresh() = monitor.refresh()
    override fun requestPermission(deviceId: Int) = monitor.requestPermission(deviceId)
}

class AppStateHolder(
    private val usbPort: UsbPort,
    private val settingsRepo: SettingsRepository,
) {
    val isUsbHostSupported: Boolean get() = usbPort.isUsbHostSupported
    val devices: StateFlow<List<AdbUsbDeviceInfo>> = usbPort.devices
    val lastPermissionDeniedDeviceId: StateFlow<Int?> = usbPort.lastPermissionDeniedDeviceId
    val settings: StateFlow<MirrorSettings> = settingsRepo.settings

    fun refreshDevices() = usbPort.refresh()

    fun requestUsbPermission(deviceId: Int) = usbPort.requestPermission(deviceId)

    fun setResolution(cap: ResolutionCap) {
        settingsRepo.update { it.copy(resolutionCap = cap) }
    }

    fun setBitRateMbps(mbps: Int) {
        settingsRepo.update { it.copy(bitRateMbps = mbps) }
    }

    fun setMaxFps(fps: Int) {
        settingsRepo.update { it.copy(maxFps = fps) }
    }

    fun setCodec(codec: VideoCodecOption) {
        settingsRepo.update { it.copy(codec = codec) }
    }

    fun setAudioEnabled(enabled: Boolean) {
        settingsRepo.update { it.copy(audioEnabled = enabled) }
    }

    fun setAudioDup(enabled: Boolean) {
        settingsRepo.update { it.copy(audioDup = enabled) }
    }

    fun setKeepScreenOn(keepOn: Boolean) {
        settingsRepo.update { it.copy(keepScreenOn = keepOn) }
    }
}
