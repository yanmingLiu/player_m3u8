package com.ai3.player_m3u8.player_m3u8

import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import org.mockito.Mockito
import kotlin.test.Test
import kotlin.test.assertEquals

internal class M3u8SoftwareCodecSelectorTest {
    @Test
    fun selectVideoDecoderNames_excludesFailedMtkCodecAndPrefersSoftware() {
        val candidates = listOf(
            M3u8SoftwareCodecSelector.CodecCandidate(
                name = "c2.mtk.avc.decoder",
                softwareOnly = false,
                hardwareAccelerated = true,
            ),
            M3u8SoftwareCodecSelector.CodecCandidate(
                name = "c2.android.avc.decoder",
                softwareOnly = true,
                hardwareAccelerated = false,
            ),
            M3u8SoftwareCodecSelector.CodecCandidate(
                name = "OMX.google.h264.decoder",
                softwareOnly = true,
                hardwareAccelerated = false,
            ),
        )

        val selected = M3u8SoftwareCodecSelector.selectVideoDecoderNames(
            candidates = candidates,
            excludedCodecNames = setOf("C2.MTK.AVC.DECODER"),
        )

        assertEquals(
            listOf("c2.android.avc.decoder", "OMX.google.h264.decoder"),
            selected,
        )
    }

    @Test
    fun selectVideoDecoderNames_withoutSoftwareCodec_fallsBackToNonExcluded() {
        val candidates = listOf(
            M3u8SoftwareCodecSelector.CodecCandidate(
                name = "c2.mtk.avc.decoder",
                softwareOnly = false,
                hardwareAccelerated = true,
            ),
            M3u8SoftwareCodecSelector.CodecCandidate(
                name = "c2.vendor.alt.decoder",
                softwareOnly = false,
                hardwareAccelerated = true,
            ),
        )

        val selected = M3u8SoftwareCodecSelector.selectVideoDecoderNames(
            candidates = candidates,
            excludedCodecNames = setOf("c2.mtk.avc.decoder"),
        )

        assertEquals(listOf("c2.vendor.alt.decoder"), selected)
    }

    @Test
    fun getDecoderInfos_audioMimeTypePassesThroughDelegate() {
        val audioCodec = Mockito.mock(MediaCodecInfo::class.java)
        val delegate = MediaCodecSelector { _, _, _ -> mutableListOf(audioCodec) }
        val selector = M3u8SoftwareCodecSelector(
            excludedCodecNames = setOf("c2.mtk.avc.decoder"),
            delegate = delegate,
        )

        val result = selector.getDecoderInfos("audio/mp4a-latm", false, false)

        assertEquals(1, result.size)
        assertEquals(audioCodec, result.single())
    }
}
