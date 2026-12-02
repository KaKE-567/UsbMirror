package com.usbmirror.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoStreamDecoderTest {

    @Test
    fun ptsNormalizerAlignsSkewedTargetClockToHostMonotonicClock() {
        var hostNowUs = 10_000_000L
        val normalizer = VideoStreamDecoder.PtsNormalizer { hostNowUs }

        // Config packets should always get PTS 0
        assertEquals(0L, normalizer.normalize(900_000_000_000L, isConfig = true))

        // First frame anchors target clock (900,000s) to host clock (10s)
        assertEquals(10_000_000L, normalizer.normalize(900_000_000_000L, isConfig = false))

        // Second frame 16.667ms later preserves delta relative to host clock
        hostNowUs = 10_016_800L
        assertEquals(10_016_667L, normalizer.normalize(900_000_016_667L, isConfig = false))

        // Minor backwards jitter never decreases PTS
        hostNowUs = 10_020_000L
        assertEquals(10_016_667L, normalizer.normalize(900_000_015_000L, isConfig = false))

        // Large clock jump (e.g. target encoder restart from 0) re-anchors cleanly
        hostNowUs = 10_500_000L
        assertEquals(10_500_000L, normalizer.normalize(0L, isConfig = false))

        // Explicit reset re-anchors to current host clock
        normalizer.reset()
        hostNowUs = 11_000_000L
        assertEquals(11_000_000L, normalizer.normalize(50_000L, isConfig = false))

        // Lower-latency later frame tightens offset so PTS never exceeds host clock
        hostNowUs = 11_010_000L // +10ms elapsed on host, +50ms on target PTS (initial frame had 40ms higher latency)
        assertEquals(11_010_000L, normalizer.normalize(100_000L, isConfig = false))
    }

    @Test
    fun videoPacketGateAcceptsPFramesAfterKeyFrameEvenWithoutSeparateConfigPacket() {
        val pFrame = StreamPacket(flags = 0, ptsUs = 100L, payload = byteArrayOf(1))
        val keyFrame = StreamPacket(flags = StreamPacket.FLAG_KEY_FRAME, ptsUs = 200L, payload = byteArrayOf(2))
        val config = StreamPacket(flags = StreamPacket.FLAG_CONFIG, ptsUs = 0L, payload = byteArrayOf(3))

        assertFalse(VideoStreamDecoder.shouldProcessVideoPacket(configuredWithCsd = false, pFrame))
        assertTrue(VideoStreamDecoder.shouldProcessVideoPacket(configuredWithCsd = false, config))
        assertTrue(VideoStreamDecoder.shouldProcessVideoPacket(configuredWithCsd = false, keyFrame))
        assertTrue(VideoStreamDecoder.shouldProcessVideoPacket(configuredWithCsd = true, pFrame))
    }
}
