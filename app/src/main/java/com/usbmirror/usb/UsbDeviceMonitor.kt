package com.usbmirror.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AdbUsbDeviceInfo(
    val deviceId: Int,
    val deviceName: String,
    val productName: String,
    val manufacturerName: String,
    val vendorId: Int,
    val productId: Int,
    val hasPermission: Boolean,
    val serialNumber: String? = null,
)

/**
 * Monitors USB Host devices with an ADB debugging interface and handles explicit USB permission requests.
 */
class UsbDeviceMonitor(
    private val context: Context,
) {
    private val usbManager: UsbManager? =
        context.getSystemService(Context.USB_SERVICE) as? UsbManager

    val isUsbHostSupported: Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST) && usbManager != null

    private val _devices = MutableStateFlow<List<AdbUsbDeviceInfo>>(emptyList())
    val devices: StateFlow<List<AdbUsbDeviceInfo>> = _devices.asStateFlow()

    private val _lastPermissionDeniedDeviceId = MutableStateFlow<Int?>(null)
    val lastPermissionDeniedDeviceId: StateFlow<Int?> = _lastPermissionDeniedDeviceId.asStateFlow()

    private var registered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device = IntentCompat.getParcelableExtra(
                        intent,
                        UsbManager.EXTRA_DEVICE,
                        UsbDevice::class.java,
                    )
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    _lastPermissionDeniedDeviceId.value = if (!granted) device?.deviceId else null
                    refresh()
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    _lastPermissionDeniedDeviceId.value = null
                    refresh()
                }
            }
        }
    }

    fun start() {
        if (!registered) {
            val filter = IntentFilter().apply {
                addAction(ACTION_USB_PERMISSION)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            ContextCompat.registerReceiver(
                context,
                usbReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            registered = true
        }
        refresh()
    }

    fun stop() {
        if (registered) {
            runCatching { context.unregisterReceiver(usbReceiver) }
            registered = false
        }
    }

    fun refresh() {
        val manager = usbManager ?: run {
            _devices.value = emptyList()
            return
        }
        _devices.value = manager.deviceList.values
            .filter { UsbTransport.findAdbInterface(it) != null }
            .map { dev ->
                val granted = manager.hasPermission(dev)
                val serial = if (granted) runCatching { dev.serialNumber }.getOrNull() else null
                AdbUsbDeviceInfo(
                    deviceId = dev.deviceId,
                    deviceName = dev.deviceName,
                    productName = dev.productName?.takeIf { it.isNotBlank() } ?: "Android Device",
                    manufacturerName = dev.manufacturerName?.takeIf { it.isNotBlank() } ?: "USB ADB",
                    vendorId = dev.vendorId,
                    productId = dev.productId,
                    hasPermission = granted,
                    serialNumber = serial,
                )
            }
            .sortedBy { it.deviceId }
    }

    fun findDeviceInfo(deviceId: Int): AdbUsbDeviceInfo? {
        refresh()
        return _devices.value.firstOrNull { it.deviceId == deviceId }
    }

    fun findMatchingDevice(
        preferredDeviceId: Int,
        vendorId: Int,
        productId: Int,
        serialNumber: String?,
    ): AdbUsbDeviceInfo? {
        refresh()
        val list = _devices.value
        list.firstOrNull { it.deviceId == preferredDeviceId }?.let { return it }
        if (!serialNumber.isNullOrBlank()) {
            list.firstOrNull {
                it.vendorId == vendorId && it.productId == productId && it.serialNumber == serialNumber
            }?.let { return it }
        }
        return list.firstOrNull { it.vendorId == vendorId && it.productId == productId }
    }

    fun findDevice(deviceId: Int): UsbDevice? =
        usbManager?.deviceList?.values?.firstOrNull { it.deviceId == deviceId }

    fun requestPermission(deviceId: Int) {
        val manager = usbManager ?: return
        val device = findDevice(deviceId) ?: return
        // Explicit Intent required whenever creating a mutable PendingIntent (android-intent-security).
        val explicitIntent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val mutabilityFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            deviceId,
            explicitIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or mutabilityFlag,
        )
        manager.requestPermission(device, pendingIntent)
    }

    fun openTransport(deviceId: Int): UsbTransport {
        val manager = usbManager ?: error("USB Host service unavailable")
        val device = findDevice(deviceId) ?: error("USB device #$deviceId is no longer connected")
        return UsbTransport.open(manager, device)
    }

    companion object {
        const val ACTION_USB_PERMISSION = "com.usbmirror.USB_PERMISSION"
    }
}
