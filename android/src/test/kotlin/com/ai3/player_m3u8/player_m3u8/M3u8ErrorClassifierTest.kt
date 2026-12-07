package com.ai3.player_m3u8.player_m3u8

import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlaybackException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class M3u8ErrorClassifierTest {
    @Test
    fun classifyValues_httpExpiredCodes_returnExpired() {
        for (status in listOf(401, 403, 410)) {
            val result = M3u8ErrorClassifier.classifyValues(
                errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                exoType = ExoPlaybackException.TYPE_SOURCE,
                httpStatusCode = status,
            )
            assertEquals(M3u8ErrorClassifier.EXPIRED, result.category)
            assertEquals(status, result.httpStatusCode)
            assertFalse(result.isVideoDecoderFailure)
        }
    }

    @Test
    fun classifyValues_http404AndParsing_returnSource() {
        val notFound = M3u8ErrorClassifier.classifyValues(
            errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            exoType = ExoPlaybackException.TYPE_SOURCE,
            causeMessage = "Response code: 404",
        )
        assertEquals(M3u8ErrorClassifier.SOURCE, notFound.category)
        assertEquals(404, notFound.httpStatusCode)

        val malformed = M3u8ErrorClassifier.classifyValues(
            errorCode = PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            exoType = ExoPlaybackException.TYPE_SOURCE,
        )
        assertEquals(M3u8ErrorClassifier.SOURCE, malformed.category)
    }

    @Test
    fun classifyValues_networkAndTimeout_returnRespectiveCategories() {
        val timeout = M3u8ErrorClassifier.classifyValues(
            errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            exoType = ExoPlaybackException.TYPE_SOURCE,
            hasTimeoutCause = true,
        )
        assertEquals(M3u8ErrorClassifier.TIMEOUT, timeout.category)

        val network = M3u8ErrorClassifier.classifyValues(
            errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            exoType = ExoPlaybackException.TYPE_SOURCE,
            hasNetworkCause = true,
        )
        assertEquals(M3u8ErrorClassifier.NETWORK, network.category)
    }

    @Test
    fun classifyValues_mtkVideoDecoderInitFailure_returnsDecoderWithCodecName() {
        val result = M3u8ErrorClassifier.classifyValues(
            errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            exoType = ExoPlaybackException.TYPE_RENDERER,
            hasCodecException = true,
            mimeType = "video/avc",
            rendererName = "MediaCodecVideoRenderer",
            causeMessage = "Decoder init failed: c2.mtk.avc.decoder, Format(3840x2160)",
        )
        assertEquals(M3u8ErrorClassifier.DECODER, result.category)
        assertEquals("c2.mtk.avc.decoder", result.failedCodecName)
        assertTrue(result.isVideoDecoderFailure)
    }

    @Test
    fun classifyValues_nonDecoderRendererFailure_returnsRenderer() {
        val result = M3u8ErrorClassifier.classifyValues(
            errorCode = PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            exoType = ExoPlaybackException.TYPE_RENDERER,
            mimeType = "audio/mp4a-latm",
            rendererName = "MediaCodecAudioRenderer",
        )
        assertEquals(M3u8ErrorClassifier.RENDERER, result.category)
        assertFalse(result.isVideoDecoderFailure)
    }
}
