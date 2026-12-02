package com.usbmirror.ui

import com.usbmirror.mirror.MirrorSettings
import com.usbmirror.mirror.ResolutionCap
import com.usbmirror.mirror.SettingsRepository
import com.usbmirror.mirror.VideoCodecOption
import com.usbmirror.usb.AdbUsbDeviceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStateHolderTest {

    private class FakeUsbPort : UsbPort {
        override val isUsbHostSupported: Boolean = true
        override val devices = MutableStateFlow(
            listOf(
                AdbUsbDeviceInfo(
                    deviceId = 42,
                    deviceName = "/dev/bus/usb/001/002",
                    productName = "Pixel 9",
                    manufacturerName = "Google",
                    vendorId = 0x18D1,
                    productId = 0x4EE7,
                    hasPermission = false,
                )
            )
        )
        override val lastPermissionDeniedDeviceId = MutableStateFlow<Int?>(null)

        var refreshCount = 0
        var lastRequestedDeviceId: Int? = null

        override fun refresh() {
            refreshCount++
        }

        override fun requestPermission(deviceId: Int) {
            lastRequestedDeviceId = deviceId
        }
    }

    private class FakeSettingsRepository : SettingsRepository {
        private val _settings = MutableStateFlow(MirrorSettings())
        override val settings: StateFlow<MirrorSettings> = _settings

        override fun update(transform: (MirrorSettings) -> MirrorSettings) {
            _settings.value = transform(_settings.value)
        }
    }

    @Test
    fun updatesSettingsAndForwardsUsbActions() {
        val usb = FakeUsbPort()
        val repo = FakeSettingsRepository()
        val holder = AppStateHolder(usb, repo)

        val defaults = holder.settings.value
        assertEquals(ResolutionCap.NATIVE, defaults.resolutionCap)
        assertEquals(0, defaults.bitRateMbps)
        assertEquals(0, defaults.maxFps)
        assertEquals("Native", defaults.bitRateLabel)
        assertEquals("Native", defaults.fpsLabel)

        holder.refreshDevices()
        assertEquals(1, usb.refreshCount)

        holder.requestUsbPermission(42)
        assertEquals(42, usb.lastRequestedDeviceId)

        holder.setResolution(ResolutionCap.NATIVE)
        holder.setBitRateMbps(16)
        holder.setMaxFps(30)
        holder.setCodec(VideoCodecOption.H265)
        holder.setAudioEnabled(false)
        holder.setAudioDup(false)
        holder.setKeepScreenOn(false)

        val updated = holder.settings.value
        assertEquals(ResolutionCap.NATIVE, updated.resolutionCap)
        assertEquals(16, updated.bitRateMbps)
        assertEquals(30, updated.maxFps)
        assertEquals(VideoCodecOption.H265, updated.codec)
        assertFalse(updated.audioEnabled)
        assertFalse(updated.audioDup)
        assertFalse(updated.keepScreenOn)
        assertTrue(holder.isUsbHostSupported)
    }
}
