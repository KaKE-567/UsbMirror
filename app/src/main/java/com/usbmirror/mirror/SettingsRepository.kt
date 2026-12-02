package com.usbmirror.mirror

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface SettingsRepository {
    val settings: StateFlow<MirrorSettings>
    fun update(transform: (MirrorSettings) -> MirrorSettings)
}

class SharedPreferencesSettingsRepository(
    context: Context,
) : SettingsRepository {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    override val settings: StateFlow<MirrorSettings> = _settings.asStateFlow()

    override fun update(transform: (MirrorSettings) -> MirrorSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        save(next)
    }

    private fun load(): MirrorSettings {
        val resName = prefs.getString(KEY_RESOLUTION, ResolutionCap.FHD_1080.name)
        val codecName = prefs.getString(KEY_CODEC, VideoCodecOption.H264.name)
        return MirrorSettings(
            resolutionCap = ResolutionCap.entries.firstOrNull { it.name == resName }
                ?: ResolutionCap.FHD_1080,
            bitRateMbps = prefs.getInt(KEY_BITRATE_MBPS, 8).coerceIn(2, 24),
            maxFps = prefs.getInt(KEY_MAX_FPS, 60).let { if (it <= 30) 30 else 60 },
            codec = VideoCodecOption.entries.firstOrNull { it.name == codecName }
                ?: VideoCodecOption.H264,
            audioEnabled = prefs.getBoolean(KEY_AUDIO_ENABLED, true),
            audioDup = prefs.getBoolean(KEY_AUDIO_DUP, true),
            keepScreenOn = prefs.getBoolean(KEY_KEEP_SCREEN_ON, true),
        )
    }

    private fun save(value: MirrorSettings) {
        prefs.edit()
            .putString(KEY_RESOLUTION, value.resolutionCap.name)
            .putInt(KEY_BITRATE_MBPS, value.bitRateMbps)
            .putInt(KEY_MAX_FPS, value.maxFps)
            .putString(KEY_CODEC, value.codec.name)
            .putBoolean(KEY_AUDIO_ENABLED, value.audioEnabled)
            .putBoolean(KEY_AUDIO_DUP, value.audioDup)
            .putBoolean(KEY_KEEP_SCREEN_ON, value.keepScreenOn)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "usbmirror_settings"
        private const val KEY_RESOLUTION = "resolution"
        private const val KEY_BITRATE_MBPS = "bitrate_mbps"
        private const val KEY_MAX_FPS = "max_fps"
        private const val KEY_CODEC = "codec"
        private const val KEY_AUDIO_ENABLED = "audio_enabled"
        private const val KEY_AUDIO_DUP = "audio_dup"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    }
}
