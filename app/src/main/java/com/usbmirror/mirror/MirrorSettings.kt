package com.usbmirror.mirror

enum class VideoCodecOption(val label: String, val cliArg: String, val mimeType: String) {
    H264("H.264 (AVC)", "h264", "video/avc"),
    H265("H.265 (HEVC)", "hevc", "video/hevc"),
}

enum class ResolutionCap(val label: String, val maxPixels: Int) {
    NATIVE("Native", 0),
    FHD_1080("1080p", 1920),
    HD_720("720p", 1280),
}

data class MirrorSettings(
    val resolutionCap: ResolutionCap = ResolutionCap.FHD_1080,
    val bitRateMbps: Int = 8,
    val maxFps: Int = 60,
    val codec: VideoCodecOption = VideoCodecOption.H264,
    val audioEnabled: Boolean = true,
    val audioDup: Boolean = true,
    val keepScreenOn: Boolean = true,
) {
    val bitRateBps: Int get() = bitRateMbps * 1_000_000
}
