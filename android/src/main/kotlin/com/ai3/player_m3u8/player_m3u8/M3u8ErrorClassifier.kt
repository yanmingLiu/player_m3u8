package com.ai3.player_m3u8.player_m3u8

import android.media.MediaCodec
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal object M3u8ErrorClassifier {
    const val SOURCE = "source"
    const val NETWORK = "network"
    const val EXPIRED = "expired"
    const val DECODER = "decoder"
    const val RENDERER = "renderer"
    const val DISPOSED = "disposed"
    const val TIMEOUT = "timeout"
    const val UNKNOWN = "unknown"

    private val CODEC_NAME_REGEX = Regex("""\b((?:c2|omx)\.[A-Za-z0-9._-]+)""", RegexOption.IGNORE_CASE)
    private val HTTP_STATUS_REGEX = Regex("""response code:\s*(\d{3})""", RegexOption.IGNORE_CASE)

    data class ErrorClassification(
        val category: String,
        val failedCodecName: String? = null,
        val isVideoDecoderFailure: Boolean = false,
        val httpStatusCode: Int? = null,
    )

    fun classify(error: PlaybackException): ErrorClassification {
        var httpStatusCode: Int? = null
        var failedCodecName: String? = null
        var mimeType: String? = null
        var hasCodecException = false
        var hasTimeoutCause = false
        var hasNetworkCause = false

        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 16) {
            when (current) {
                is HttpDataSource.InvalidResponseCodeException -> {
                    httpStatusCode = current.responseCode
                }
                is MediaCodecRenderer.DecoderInitializationException -> {
                    hasCodecException = true
                    if (failedCodecName == null) {
                        failedCodecName = current.codecInfo?.name
                            ?: extractCodecName(current.message)
                    }
                    if (mimeType == null) {
                        mimeType = current.mimeType
                    }
                }
                is MediaCodecDecoderException -> {
                    hasCodecException = true
                    if (failedCodecName == null) {
                        failedCodecName = current.codecInfo?.name
                            ?: extractCodecName(current.message)
                    }
                }
                is MediaCodec.CodecException -> {
                    hasCodecException = true
                }
                is SocketTimeoutException -> {
                    hasTimeoutCause = true
                }
                is UnknownHostException,
                is ConnectException,
                is NoRouteToHostException,
                is SSLException,
                -> {
                    hasNetworkCause = true
                }
            }
            if (failedCodecName == null) {
                failedCodecName = extractCodecName(current.message)
            }
            if (httpStatusCode == null) {
                httpStatusCode = extractHttpStatusCode(current.message)
            }
            current = current.cause
            depth += 1
        }

        val exoError = error as? ExoPlaybackException
        val rendererFormatMime = exoError?.rendererFormat?.sampleMimeType
        return classifyValues(
            errorCode = error.errorCode,
            exoType = exoError?.type,
            httpStatusCode = httpStatusCode,
            hasCodecException = hasCodecException,
            hasTimeoutCause = hasTimeoutCause,
            hasNetworkCause = hasNetworkCause,
            failedCodecName = failedCodecName,
            mimeType = mimeType ?: rendererFormatMime,
            rendererName = exoError?.rendererName,
            causeMessage = error.cause?.message ?: error.message,
        )
    }

    internal fun classifyValues(
        errorCode: Int,
        exoType: Int? = null,
        httpStatusCode: Int? = null,
        hasCodecException: Boolean = false,
        hasTimeoutCause: Boolean = false,
        hasNetworkCause: Boolean = false,
        failedCodecName: String? = null,
        mimeType: String? = null,
        rendererName: String? = null,
        causeMessage: String? = null,
    ): ErrorClassification {
        val resolvedCodecName = failedCodecName ?: extractCodecName(causeMessage)
        val resolvedHttpStatus = httpStatusCode ?: extractHttpStatusCode(causeMessage)
        val isVideoFailure = isVideoDecoderContext(
            mimeType = mimeType,
            rendererName = rendererName,
            codecName = resolvedCodecName,
            message = causeMessage,
        )

        if (resolvedHttpStatus != null) {
            val category = if (resolvedHttpStatus in setOf(401, 403, 410)) EXPIRED else SOURCE
            return ErrorClassification(
                category = category,
                failedCodecName = resolvedCodecName,
                isVideoDecoderFailure = false,
                httpStatusCode = resolvedHttpStatus,
            )
        }

        if (errorCode == PlaybackException.ERROR_CODE_AUTHENTICATION_EXPIRED) {
            return ErrorClassification(category = EXPIRED)
        }

        if (
            hasTimeoutCause ||
            errorCode == PlaybackException.ERROR_CODE_TIMEOUT ||
            errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        ) {
            return ErrorClassification(category = TIMEOUT)
        }

        if (
            hasNetworkCause ||
            errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        ) {
            return ErrorClassification(category = NETWORK)
        }

        if (
            hasCodecException ||
            errorCode in DECODER_ERROR_CODES
        ) {
            return ErrorClassification(
                category = DECODER,
                failedCodecName = resolvedCodecName,
                isVideoDecoderFailure = isVideoFailure,
            )
        }

        if (
            exoType == ExoPlaybackException.TYPE_RENDERER ||
            errorCode in RENDERER_ERROR_CODES
        ) {
            return ErrorClassification(
                category = RENDERER,
                failedCodecName = resolvedCodecName,
                isVideoDecoderFailure = isVideoFailure,
            )
        }

        if (
            exoType == ExoPlaybackException.TYPE_SOURCE ||
            errorCode in SOURCE_ERROR_CODES
        ) {
            return ErrorClassification(category = SOURCE)
        }

        return ErrorClassification(
            category = UNKNOWN,
            failedCodecName = resolvedCodecName,
            isVideoDecoderFailure = isVideoFailure,
        )
    }

    internal fun extractCodecName(message: String?): String? {
        if (message.isNullOrBlank()) return null
        return CODEC_NAME_REGEX.find(message)?.groupValues?.getOrNull(1)
    }

    internal fun extractHttpStatusCode(message: String?): Int? {
        if (message.isNullOrBlank()) return null
        return HTTP_STATUS_REGEX.find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun isVideoDecoderContext(
        mimeType: String?,
        rendererName: String?,
        codecName: String?,
        message: String?,
    ): Boolean {
        if (mimeType?.startsWith("video/", ignoreCase = true) == true) {
            return true
        }
        if (rendererName?.contains("video", ignoreCase = true) == true) {
            return true
        }
        val lowerCodec = codecName?.lowercase() ?: ""
        if (
            lowerCodec.contains("avc") ||
            lowerCodec.contains("hevc") ||
            lowerCodec.contains("h264") ||
            lowerCodec.contains("h265") ||
            lowerCodec.contains("vp8") ||
            lowerCodec.contains("vp9") ||
            lowerCodec.contains("av1") ||
            lowerCodec.contains("mpeg4") ||
            lowerCodec.contains("video")
        ) {
            return true
        }
        val lowerMsg = message?.lowercase() ?: ""
        return lowerMsg.contains("video/") ||
            lowerMsg.contains("mediacodecvideorenderer")
    }

    private val DECODER_ERROR_CODES = setOf(
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
    )

    private val RENDERER_ERROR_CODES = setOf(
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
        PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED,
        PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED,
    )

    private val SOURCE_ERROR_CODES = setOf(
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
        PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
    )
}
