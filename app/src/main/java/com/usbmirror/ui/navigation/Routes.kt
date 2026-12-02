package com.usbmirror.ui.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
data object HomeRoute : NavKey

@Serializable
data class MirrorRoute(
    val deviceId: Int,
    val deviceName: String,
) : NavKey

@Serializable
data object SettingsRoute : NavKey
