package com.ai3.player_m3u8.player_m3u8

import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

/**
 * [MediaCodecSelector] that excludes previously failed hardware video decoders
 * (for example `c2.mtk.avc.decoder` on MTK 4K/high-profile streams) and prefers
 * software video decoders while keeping audio decoder selection untouched.
 */
internal class M3u8SoftwareCodecSelector(
    excludedCodecNames: Set<String> = emptySet(),
    private val delegate: MediaCodecSelector = MediaCodecSelector.DEFAULT,
) : MediaCodecSelector {
    private val normalizedExcludedNames: Set<String> = excludedCodecNames
        .mapNotNull { it.trim().takeIf(String::isNotEmpty)?.lowercase() }
        .toSet()

    override fun getDecoderInfos(
        mimeType: String,
        requiresSecureDecoder: Boolean,
        requiresTunnelingDecoder: Boolean,
    ): MutableList<MediaCodecInfo> {
        val allDecoders = delegate.getDecoderInfos(
            mimeType,
            requiresSecureDecoder,
            requiresTunnelingDecoder,
        )
        if (!MimeTypes.isVideo(mimeType) || allDecoders.isEmpty()) {
            return allDecoders.toMutableList()
        }
        return selectVideoDecoders(
            allDecoders = allDecoders,
            excludedCodecNames = normalizedExcludedNames,
        ).toMutableList()
    }

    internal data class CodecCandidate(
        val name: String,
        val softwareOnly: Boolean,
        val hardwareAccelerated: Boolean,
    )

    companion object {
        internal fun selectVideoDecoders(
            allDecoders: List<MediaCodecInfo>,
            excludedCodecNames: Set<String>,
        ): List<MediaCodecInfo> {
            if (allDecoders.isEmpty()) {
                return emptyList()
            }
            val normalizedExcluded = excludedCodecNames
                .mapNotNull { it.trim().takeIf(String::isNotEmpty)?.lowercase() }
                .toSet()
            val candidates = allDecoders.map { info ->
                CodecCandidate(
                    name = info.name,
                    softwareOnly = info.softwareOnly,
                    hardwareAccelerated = info.hardwareAccelerated,
                )
            }
            val selectedNames = selectVideoDecoderNames(candidates, normalizedExcluded)
            val byName = allDecoders.associateBy { it.name.lowercase() }
            val result = selectedNames.mapNotNull { byName[it.lowercase()] }
            return if (result.isNotEmpty()) result else allDecoders
        }

        internal fun selectVideoDecoderNames(
            candidates: List<CodecCandidate>,
            excludedCodecNames: Set<String>,
        ): List<String> {
            if (candidates.isEmpty()) {
                return emptyList()
            }
            val normalizedExcluded = excludedCodecNames
                .mapNotNull { it.trim().takeIf(String::isNotEmpty)?.lowercase() }
                .toSet()
            val nonExcluded = candidates.filterNot { candidate ->
                candidate.name.lowercase() in normalizedExcluded
            }
            val pool = if (nonExcluded.isNotEmpty()) nonExcluded else candidates
            val software = pool.filter { isSoftwareCodec(it) }
            val chosen = if (software.isNotEmpty()) software else pool
            return chosen.map { it.name }
        }

        internal fun isSoftwareCodec(candidate: CodecCandidate): Boolean {
            if (candidate.softwareOnly || !candidate.hardwareAccelerated) {
                return true
            }
            val lower = candidate.name.lowercase()
            return lower.startsWith("c2.android.") ||
                lower.startsWith("omx.google.") ||
                lower.contains(".sw.") ||
                lower.contains("ffmpeg")
        }
    }
}
