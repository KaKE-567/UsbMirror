package com.usbmirror

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessResumed
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.usbmirror.mirror.MirrorSessionController
import com.usbmirror.mirror.SharedPreferencesSettingsRepository
import com.usbmirror.ui.AndroidUsbPort
import com.usbmirror.ui.AppStateHolder
import com.usbmirror.ui.navigation.HomeRoute
import com.usbmirror.ui.navigation.MirrorRoute
import com.usbmirror.ui.navigation.SettingsRoute
import com.usbmirror.ui.screens.HomeScreen
import com.usbmirror.ui.screens.MirrorScreen
import com.usbmirror.ui.screens.SettingsScreen
import com.usbmirror.ui.theme.UsbMirrorTheme
import com.usbmirror.usb.UsbDeviceMonitor

class MainActivity : ComponentActivity() {

    private lateinit var usbMonitor: UsbDeviceMonitor

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        usbMonitor = UsbDeviceMonitor(applicationContext)
        val settingsRepo = SharedPreferencesSettingsRepository(applicationContext)
        val stateHolder = AppStateHolder(AndroidUsbPort(usbMonitor), settingsRepo)
        val sessionController = MirrorSessionController(applicationContext, usbMonitor)

        setContent {
            val windowSizeClass = calculateWindowSizeClass(this)

            DisposableEffect(Unit) {
                usbMonitor.start()
                onDispose {
                    usbMonitor.stop()
                    sessionController.stop()
                }
            }

            UsbMirrorTheme {
                val backStack = rememberNavBackStack(HomeRoute)
                val devices by stateHolder.devices.collectAsStateWithLifecycle()
                val deniedDeviceId by stateHolder.lastPermissionDeniedDeviceId.collectAsStateWithLifecycle()
                val settings by stateHolder.settings.collectAsStateWithLifecycle()

                NavDisplay(
                    backStack = backStack,
                    onBack = { backStack.removeLastOrNull() },
                    entryDecorators = listOf(
                        rememberSaveableStateHolderNavEntryDecorator(),
                        rememberViewModelStoreNavEntryDecorator(),
                    ),
                    entryProvider = entryProvider {
                        entry<HomeRoute> {
                            HomeScreen(
                                isUsbHostSupported = stateHolder.isUsbHostSupported,
                                devices = devices,
                                deniedDeviceId = deniedDeviceId,
                                settings = settings,
                                widthSizeClass = windowSizeClass.widthSizeClass,
                                onRefresh = stateHolder::refreshDevices,
                                onRequestPermission = stateHolder::requestUsbPermission,
                                onStartMirror = { dev ->
                                    backStack.add(
                                        MirrorRoute(
                                            deviceId = dev.deviceId,
                                            deviceName = "${dev.manufacturerName} ${dev.productName}",
                                        )
                                    )
                                },
                                onOpenSettings = dropUnlessResumed {
                                    backStack.add(SettingsRoute)
                                },
                            )
                        }

                        entry<MirrorRoute> { route ->
                            MirrorScreen(
                                deviceId = route.deviceId,
                                deviceName = route.deviceName,
                                settings = settings,
                                sessionController = sessionController,
                                onBack = { backStack.removeLastOrNull() },
                            )
                        }

                        entry<SettingsRoute> {
                            SettingsScreen(
                                settings = settings,
                                onSelectResolution = stateHolder::setResolution,
                                onSelectBitRateMbps = stateHolder::setBitRateMbps,
                                onSelectMaxFps = stateHolder::setMaxFps,
                                onSelectCodec = stateHolder::setCodec,
                                onToggleAudio = stateHolder::setAudioEnabled,
                                onToggleAudioDup = stateHolder::setAudioDup,
                                onToggleKeepScreenOn = stateHolder::setKeepScreenOn,
                                onBack = { backStack.removeLastOrNull() },
                            )
                        }
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (::usbMonitor.isInitialized) {
            usbMonitor.refresh()
        }
    }
}
