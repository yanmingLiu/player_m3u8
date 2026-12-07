package com.ai3.player_m3u8.player_m3u8

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import io.flutter.plugin.common.EventChannel
import io.flutter.view.TextureRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class M3u8AndroidPlayer(
    private val context: Context,
    private val videoUrl: String,
    private val audioUrl: String?,
    private val videoHeaders: Map<String, String>,
    private val audioHeaders: Map<String, String>?,
    private val cacheKey: String?,
    sourceType: M3u8SourceType,
    private val initialPositionMs: Long,
    private var playbackSpeed: Float,
    private var volume: Float,
    private var isMuted: Boolean,
    private val externalSubtitles: List<Map<String, Any?>>,
    private var selectedSubtitleId: String?,
    private var selectedAudioTrackId: String?,
    recoveryPolicy: M3u8RecoveryPolicy,
    private val surfaceProducer: TextureRegistry.SurfaceProducer,
    private val eventSinkProvider: () -> EventChannel.EventSink?,
    private val sourceGeneration: Int = 0,
) : TextureRegistry.SurfaceProducer.Callback, Player.Listener, AnalyticsListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val playbackHandler = M3u8PlaybackThread.handler
    private val playbackLooper = M3u8PlaybackThread.looper
    private val playerId = surfaceProducer.id()

    private var player: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null

    @Volatile
    private var disposed = false

    @Volatile
    private var currentSurface: Surface? = null

    private var savedState: SavedState? = null
    private var lastProgressSentAt = 0L
    private var lastDiagnosticsSentAt = 0L
    private var initialized = false
    private var hasFirstFrame = false
    private val createdAtMs = SystemClock.elapsedRealtime()
    private var startupTimeMs = 0L
    private var rebufferCount = 0
    private var rebufferDurationMs = 0L
    private var rebufferStartedAtMs = 0L
    private var droppedFrames = 0
    private var videoBitrate = 0
    private var observedBitrate = 0
    private var qualitySwitchCount = 0
    private var wasPlayingBeforeBuffering = false
    private var availableQualities = listOf<Map<String, Any?>>()
    private var selectedQuality = autoQuality()
    private var availableSubtitles = normalizeExternalSubtitles(externalSubtitles)
    private var selectedSubtitle = availableSubtitles.firstOrNull { it["id"] == selectedSubtitleId }
    private var currentSubtitleText = ""
    private var availableAudioTracks = listOf<Map<String, Any?>>()
    private var selectedAudioTrack = availableAudioTracks.firstOrNull { it["id"] == selectedAudioTrackId }
    private var recoveryPolicy = recoveryPolicy.normalized()
    private val resolvedSourceType = sourceType.resolve(videoUrl)
    private val isHlsSource = resolvedSourceType == M3u8SourceType.HLS
    private val effectiveAudioHeaders = audioHeaders ?: videoHeaders
    private var recoveryCount = 0
    private var lastRecoveryReason = ""
    private var lastRecoveredRebufferCount = 0
    private var lastRecoveryAtMs = 0L
    private var decoderFallbackAttempted = false
    private var internalErrorRecoveryAttempted = false
    private var useSoftwareDecoder = false
    private val failedHardwareCodecs = linkedSetOf<String>()
    private var failedHardwareCodec: String? = null
    private var activeVideoDecoderName: String? = null
    private var usingDiskCache = false
    private var lastCreateDurationMs = 0L
    private var lastReleaseDurationMs = 0L
    private val sourceDebugId = M3u8Log.sourceDebugId(videoUrl)
    private val playbackSessionId = "$sourceDebugId-$createdAtMs"
    private val videoTrackCompatLimit = videoTrackCompatLimit()
    private val diskCachePrefetcher = if (isHlsSource) {
        M3u8DiskCachePrefetcher(
            context = context,
            url = videoUrl,
            headers = videoHeaders,
            cacheKey = cacheKey,
            playerIdProvider = { playerId },
            eventSinkProvider = eventSinkProvider,
            qualityProvider = { selectedQuality },
            audioUrl = audioUrl,
            audioHeaders = effectiveAudioHeaders,
        )
    } else {
        null
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            if (disposed) {
                return
            }
            sendProgress()
            playbackHandler.postDelayed(this, PROGRESS_INTERVAL_MS)
        }
    }

    init {
        logInfo(
            "init playerId=$playerId gen=$sourceGeneration source=$sourceDebugId " +
                "sourceType=$resolvedSourceType videoHeaderCount=${videoHeaders.size} " +
                "audioUrl=${audioUrl != null} decoderFallback=true " +
                "trackCompat=${videoTrackCompatLimit?.name ?: "none"} " +
                "device=${Build.MANUFACTURER}/${Build.MODEL} sdk=${Build.VERSION.SDK_INT}",
        )
        surfaceProducer.setCallback(this)
        currentSurface = surfaceProducer.getSurface()
        runOnPlayback {
            if (disposed) {
                return@runOnPlayback
            }
            createPlayer(currentSurface)
            diskCachePrefetcher?.restartFrom(initialPositionMs)
            playbackHandler.post(progressRunnable)
        }
    }

    fun play() {
        runOnPlayback {
            if (disposed) return@runOnPlayback
            logInfo("play playerId=$playerId gen=$sourceGeneration source=$sourceDebugId")
            val currentPlayer = player ?: return@runOnPlayback
            currentPlayer.playbackParameters = PlaybackParameters(playbackSpeed)
            currentPlayer.playWhenReady = true
            if (currentPlayer.playbackState == Player.STATE_BUFFERING) {
                sendPlaybackEvent("buffering")
            }
        }
    }

    fun pause() {
        runOnPlayback {
            if (disposed) return@runOnPlayback
            logInfo("pause playerId=$playerId gen=$sourceGeneration source=$sourceDebugId")
            player?.playWhenReady = false
            sendPlaybackEvent("paused")
        }
    }

    fun seekTo(positionMs: Long) {
        runOnPlayback {
            if (disposed) return@runOnPlayback
            logInfo(
                "seek playerId=$playerId gen=$sourceGeneration source=$sourceDebugId " +
                    "positionMs=${positionMs.coerceAtLeast(0L)}",
            )
            player?.seekTo(positionMs)
            diskCachePrefetcher?.restartFrom(positionMs)
            sendProgress(force = true)
        }
    }

    fun setQuality(quality: Map<String, Any?>): Boolean {
        if (!isHlsSource) {
            return false
        }
        runOnPlayback {
            if (disposed) return@runOnPlayback
            val isAuto = quality["isAuto"] as? Boolean ?: false
            selectedQuality = if (isAuto) {
                autoQuality()
            } else {
                qualityPayload(
                    width = (quality["width"] as? Number)?.toInt() ?: 0,
                    height = (quality["height"] as? Number)?.toInt() ?: 0,
                    bitrate = (quality["bitrate"] as? Number)?.toInt() ?: 0,
                )
            }
            qualitySwitchCount += 1
            applySelectedQuality()
            diskCachePrefetcher?.restartFrom(player?.currentPosition?.coerceAtLeast(0L) ?: 0L)
            sendProgress(force = true, includeFullTracks = true)
        }
        return true
    }

    fun setRecoveryPolicy(policy: M3u8RecoveryPolicy) {
        runOnPlayback {
            if (disposed) return@runOnPlayback
            recoveryPolicy = policy.normalized()
            sendProgress(force = true)
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        runOnPlayback {
            if (disposed) return@runOnPlayback
            playbackSpeed = speed.coerceIn(0.25f, 2.0f)
            player?.playbackParameters = PlaybackParameters(playbackSpeed)
            sendProgress(force = true)
        }
    }

    fun setVolume(volume: Float) {
        setSystemVolumeState(volume)
    }

    fun setSystemVolumeState(volume: Float) {
        runOnPlayback {
            if (disposed) return@runOnPlayback
            this.volume = volume.coerceIn(0f, 1f)
            sendProgress(force = true)
        }
    }

    fun setMuted(isMuted: Boolean) {
        runOnPlayback {
            if (disposed) return@runOnPlayback
            this.isMuted = isMuted
            applyVolume()
            sendProgress(force = true)
        }
    }

    fun setSubtitle(subtitleId: String?) {
        runOnPlayback {
            if (disposed) return@runOnPlayback
            selectedSubtitleId = subtitleId
            selectedSubtitle = availableSubtitles.firstOrNull { it["id"] == subtitleId }
            applySelectedSubtitle()
            currentSubtitleText = ""
            if (subtitleId == null) {
                sendEvent(
                    fullPlaybackPayload("progress") + mapOf("subtitleText" to ""),
                )
            } else {
                sendProgress(force = true, includeFullTracks = true)
            }
        }
    }

    fun setAudioTrack(audioTrackId: String?) {
        runOnPlayback {
            if (disposed) return@runOnPlayback
            selectedAudioTrackId = audioTrackId
            selectedAudioTrack = availableAudioTracks.firstOrNull { it["id"] == audioTrackId }
            applySelectedAudioTrack()
            sendProgress(force = true, includeFullTracks = true)
        }
    }

    private fun applyVolume() {
        player?.volume = effectiveVolume()
    }

    private fun effectiveVolume(): Float {
        return if (isMuted) 0f else 1f
    }

    fun dispose(onReleased: (() -> Unit)? = null) {
        if (disposed) {
            onReleased?.let { runOnMain(it) }
            return
        }
        disposed = true
        logInfo("dispose playerId=$playerId gen=$sourceGeneration source=$sourceDebugId")
        diskCachePrefetcher?.cancel()
        runOnMain {
            runCatching { surfaceProducer.setCallback(null) }
        }
        runOnPlayback {
            playbackHandler.removeCallbacks(progressRunnable)
            val currentPlayer = player
            player = null
            trackSelector = null
            currentSurface = null
            if (currentPlayer != null) {
                releaseExoPlayer(currentPlayer, reason = "dispose")
            }
            mainHandler.post {
                runCatching { surfaceProducer.release() }
                onReleased?.invoke()
            }
        }
    }

    override fun onSurfaceAvailable() {
        val surface = runCatching { surfaceProducer.getSurface() }.getOrNull()
        currentSurface = surface
        runOnPlayback {
            if (disposed) return@runOnPlayback
            logInfo(
                "surfaceAvailable playerId=$playerId source=$sourceDebugId " +
                    "recreate=${player == null}",
            )
            if (player == null) {
                createPlayer(surface, savedState)
                savedState = null
            } else {
                player?.setVideoSurface(surface)
            }
        }
    }

    override fun onSurfaceCleanup() {
        currentSurface = null
        if (disposed) {
            return
        }
        val latch = CountDownLatch(1)
        runOnPlayback {
            try {
                val currentPlayer = player ?: return@runOnPlayback
                logInfo(
                    "surfaceCleanup playerId=$playerId source=$sourceDebugId " +
                        "positionMs=${currentPlayer.currentPosition.coerceAtLeast(0L)} " +
                        "playWhenReady=${currentPlayer.playWhenReady}",
                )
                savedState = SavedState(
                    positionMs = currentPlayer.currentPosition.coerceAtLeast(0L),
                    playWhenReady = currentPlayer.playWhenReady,
                )
                player = null
                trackSelector = null
                initialized = false
                hasFirstFrame = false
                activeVideoDecoderName = null
                releaseExoPlayer(currentPlayer, reason = "surfaceCleanup")
            } finally {
                latch.countDown()
            }
        }
        if (Looper.myLooper() != playbackLooper) {
            val completed = runCatching {
                latch.await(SURFACE_CLEANUP_WAIT_MS, TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
            if (!completed) {
                M3u8Log.warn(
                    "surfaceCleanupWaitTimeout playerId=$playerId source=$sourceDebugId " +
                        "timeoutMs=$SURFACE_CLEANUP_WAIT_MS",
                )
            }
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        logInfo(
            "state playerId=$playerId source=$sourceDebugId " +
                "state=${playbackState.name()} positionMs=${player?.currentPosition?.coerceAtLeast(0L) ?: 0L} " +
                "durationMs=${player?.duration?.takeIf { it >= 0L } ?: 0L} " +
                "bufferedMs=${player?.bufferedPosition?.coerceAtLeast(0L) ?: 0L} " +
                "playWhenReady=${player?.playWhenReady}",
        )
        when (playbackState) {
            Player.STATE_BUFFERING -> {
                if (initialized && wasPlayingBeforeBuffering) {
                    rebufferCount += 1
                    if (rebufferStartedAtMs == 0L) {
                        rebufferStartedAtMs = SystemClock.elapsedRealtime()
                    }
                    if (
                        recoveryPolicy.isEnabled &&
                        rebufferCount - lastRecoveredRebufferCount >= recoveryPolicy.rebufferThreshold
                    ) {
                        attemptRecovery("rebuffer")
                    }
                }
                sendPlaybackEvent("buffering")
            }
            Player.STATE_READY -> {
                finishRebufferTiming()
                if (!initialized) {
                    initialized = true
                    sendInitialized()
                }
                if (player?.playWhenReady == true) {
                    sendPlaybackEvent("playing")
                } else {
                    sendPlaybackEvent("paused")
                }
            }
            Player.STATE_ENDED -> {
                finishRebufferTiming()
                sendPlaybackEvent("completed")
            }
            Player.STATE_IDLE -> finishRebufferTiming()
        }
        wasPlayingBeforeBuffering = player?.isPlaying == true ||
            (playbackState == Player.STATE_READY && player?.playWhenReady == true)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        val currentState = player?.playbackState
        logInfo(
            "isPlaying playerId=$playerId source=$sourceDebugId " +
                "value=$isPlaying state=${currentState?.name()} " +
                "positionMs=${player?.currentPosition?.coerceAtLeast(0L) ?: 0L}",
        )
        if (isPlaying) {
            sendPlaybackEvent("playing")
        } else if (
            currentState != Player.STATE_ENDED &&
            (currentState != Player.STATE_BUFFERING || player?.playWhenReady == false)
        ) {
            sendPlaybackEvent("paused")
        }
    }

    override fun onTracksChanged(tracks: Tracks) {
        if (isHlsSource) {
            availableQualities = tracks.groups.filter { it.type() == C.TRACK_TYPE_VIDEO }
                .flatMap { group -> (0 until group.length).map { group.getTrackFormat(it) } }
                .filter { it.height > 0 || it.width > 0 || it.bitrate > 0 }
                .map { qualityPayload(it.width, it.height, it.bitrate) }
                .distinctBy { it["id"] }
                .sortedWith(
                    compareByDescending<Map<String, Any?>> { it["height"] as? Int ?: 0 }
                        .thenByDescending { it["bitrate"] as? Int ?: 0 },
                )
        }
        videoBitrate = tracks.groups
            .flatMap { group ->
                (0 until group.length)
                    .filter { group.isTrackSelected(it) }
                    .map { group.getTrackFormat(it) }
            }
            .firstOrNull { format ->
                format.sampleMimeType?.startsWith("video/") == true ||
                    format.width > 0 ||
                    format.height > 0
            }
            ?.bitrate
            ?.takeIf { it > 0 }
            ?: videoBitrate
        mergeTextTracks(tracks)
        mergeAudioTracks(tracks)
        selectedSubtitle = availableSubtitles.firstOrNull { it["id"] == selectedSubtitleId }
        selectedAudioTrack = availableAudioTracks.firstOrNull { it["id"] == selectedAudioTrackId }
        applySelectedSubtitle()
        applySelectedAudioTrack()
        sendProgress(force = true, includeFullTracks = true)
    }

    override fun onCues(cueGroup: CueGroup) {
        val text = cueGroup.cues
            .mapNotNull { cue -> cue.text?.toString()?.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(separator = "\n")
        currentSubtitleText = text
        sendEvent(slimPlaybackPayload("progress") + mapOf("subtitleText" to text))
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        logInfo(
            "videoSize playerId=$playerId source=$sourceDebugId " +
                "width=${videoSize.width} height=${videoSize.height} " +
                "rotation=${videoSize.unappliedRotationDegrees}",
        )
        if (initialized) {
            sendInitialized()
        }
    }

    override fun onVideoDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        activeVideoDecoderName = decoderName
        logInfo(
            "videoDecoder playerId=$playerId source=$sourceDebugId " +
                "decoder=$decoderName mode=${decoderModeLabel()} initMs=$initializationDurationMs",
        )
    }

    override fun onPlayerError(error: PlaybackException) {
        val classification = M3u8ErrorClassifier.classify(error)
        val details = playbackErrorDetails(error, classification)
        logPlayerError(error, details)
        finishRebufferTiming()

        val isDecoderOrRenderer =
            classification.category == M3u8ErrorClassifier.DECODER ||
                classification.category == M3u8ErrorClassifier.RENDERER

        if (isDecoderOrRenderer) {
            if (
                !decoderFallbackAttempted &&
                (classification.isVideoDecoderFailure ||
                    classification.category == M3u8ErrorClassifier.DECODER)
            ) {
                if (recoverWithSoftwareDecoder(error, classification)) {
                    return
                }
            }
            if (!internalErrorRecoveryAttempted) {
                internalErrorRecoveryAttempted = true
                if (attemptRecovery("error:${error.errorCodeName}")) {
                    return
                }
            }
        }

        val recoveryAttempted =
            isDecoderOrRenderer && (decoderFallbackAttempted || internalErrorRecoveryAttempted)
        val finalDetails = details + mapOf(
            "recoveryAttempted" to recoveryAttempted,
            "recoverySucceeded" to false,
        )
        sendEvent(
            fullPlaybackPayload("error") + mapOf(
                "error" to playbackErrorPayload(
                    error = error,
                    classification = classification,
                    details = finalDetails,
                    recoveryAttempted = recoveryAttempted,
                    recoverySucceeded = false,
                ),
            ),
        )
    }

    override fun onRenderedFirstFrame(
        eventTime: AnalyticsListener.EventTime,
        output: Any,
        renderTimeMs: Long,
    ) {
        if (startupTimeMs == 0L) {
            startupTimeMs = (SystemClock.elapsedRealtime() - createdAtMs).coerceAtLeast(0L)
        }
        if (!hasFirstFrame) {
            hasFirstFrame = true
            logInfo(
                "firstFrame playerId=$playerId gen=$sourceGeneration source=$sourceDebugId " +
                    "startupMs=$startupTimeMs decoder=${activeVideoDecoderName ?: "unknown"} " +
                    "mode=${decoderModeLabel()}",
            )
            sendEvent(fullPlaybackPayload("firstFrame"))
        }
    }

    override fun onDroppedVideoFrames(
        eventTime: AnalyticsListener.EventTime,
        droppedFrames: Int,
        elapsedMs: Long,
    ) {
        this.droppedFrames += droppedFrames.coerceAtLeast(0)
        sendProgress(force = true)
    }

    override fun onBandwidthEstimate(
        eventTime: AnalyticsListener.EventTime,
        totalLoadTimeMs: Int,
        totalBytesLoaded: Long,
        bitrateEstimate: Long,
    ) {
        observedBitrate = bitrateEstimate
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
            .coerceAtLeast(0)
    }

    private fun recoverWithSoftwareDecoder(
        error: PlaybackException,
        classification: M3u8ErrorClassifier.ErrorClassification,
    ): Boolean {
        val currentPlayer = player ?: return false
        decoderFallbackAttempted = true
        useSoftwareDecoder = true
        val failedCodec = classification.failedCodecName ?: activeVideoDecoderName
        if (!failedCodec.isNullOrBlank()) {
            failedHardwareCodec = failedCodec
            failedHardwareCodecs.add(failedCodec)
        }
        val positionMs = currentPlayer.currentPosition.coerceAtLeast(0L)
        val shouldPlay = currentPlayer.playWhenReady
        recoveryCount += 1
        lastRecoveryReason = "decoder_fallback:${failedCodec ?: error.errorCodeName}"
        lastRecoveryAtMs = SystemClock.elapsedRealtime()
        initialized = false
        hasFirstFrame = false
        activeVideoDecoderName = null
        player = null
        trackSelector = null

        M3u8Log.warn(
            "decoderFallback playerId=$playerId gen=$sourceGeneration source=$sourceDebugId " +
                "failedCodec=${failedCodec ?: "unknown"} positionMs=$positionMs shouldPlay=$shouldPlay",
        )
        releaseExoPlayer(currentPlayer, reason = "decoderFallback")
        if (disposed) {
            return false
        }
        createPlayer(currentSurface, SavedState(positionMs = positionMs, playWhenReady = shouldPlay))
        sendEvent(fullPlaybackPayload("buffering"))
        return true
    }

    private fun createPlayer(surface: Surface?, state: SavedState? = null) {
        val createStartNs = System.nanoTime()
        val mediaItemBuilder = MediaItem.Builder().setUri(videoUrl)
        if (isHlsSource) {
            mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        val subtitleConfigurations = availableSubtitles
            .filter { it["url"] is String }
            .mapNotNull { subtitleConfiguration(it) }
        if (subtitleConfigurations.isNotEmpty()) {
            mediaItemBuilder.setSubtitleConfigurations(subtitleConfigurations)
        }
        val mediaItem = mediaItemBuilder.build()
        val mediaResolution = M3u8CacheManager.resolveMediaDataSourceFactory(
            context = context,
            headers = videoHeaders,
            cacheKey = cacheKey,
            preferNonBlocking = true,
        )
        usingDiskCache = mediaResolution.usingDiskCache
        val videoMediaSourceFactory = DefaultMediaSourceFactory(mediaResolution.factory)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                MIN_BUFFER_MS,
                MAX_BUFFER_MS,
                BUFFER_FOR_PLAYBACK_MS,
                BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            )
            .build()
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
        if (useSoftwareDecoder) {
            renderersFactory.setMediaCodecSelector(M3u8SoftwareCodecSelector(failedHardwareCodecs))
        }
        val trackSelector = DefaultTrackSelector(context)
        this.trackSelector = trackSelector
        applySelectedQuality(trackSelector)
        applySelectedSubtitle(trackSelector)
        logInfo(
            "createPlayer playerId=$playerId gen=$sourceGeneration source=$sourceDebugId " +
                "sourceType=$resolvedSourceType initialPositionMs=$initialPositionMs restore=${state != null} " +
                "restorePositionMs=${state?.positionMs ?: 0L} " +
                "restorePlayWhenReady=${state?.playWhenReady} decoderFallback=true " +
                "decoderMode=${decoderModeLabel()} cacheMode=${if (usingDiskCache) "disk" else "direct"} " +
                "trackCompat=${videoTrackCompatLimit?.description() ?: "none"} " +
                "bufferMs=$MIN_BUFFER_MS-$MAX_BUFFER_MS",
        )
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val newPlayer = ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(videoMediaSourceFactory)
            .setLoadControl(loadControl)
            .setTrackSelector(trackSelector)
            .setLooper(playbackLooper)
            .setReleaseTimeoutMs(RELEASE_TIMEOUT_MS)
            .setDetachSurfaceTimeoutMs(DETACH_SURFACE_TIMEOUT_MS)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        newPlayer.addListener(this)
        newPlayer.addAnalyticsListener(this)
        newPlayer.playbackParameters = PlaybackParameters(playbackSpeed)
        newPlayer.volume = effectiveVolume()
        if (audioUrl != null) {
            val audioMediaSourceFactory = DefaultMediaSourceFactory(
                M3u8CacheManager.mediaDataSourceFactory(
                    context = context,
                    headers = effectiveAudioHeaders,
                    cacheKey = cacheKey,
                    preferNonBlocking = true,
                ),
            )
            val audioMediaSource = audioMediaSourceFactory.createMediaSource(
                MediaItem.Builder()
                    .setUri(audioUrl)
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build(),
            )
            val videoMediaSource = videoMediaSourceFactory.createMediaSource(mediaItem)
            val mergedSource = MergingMediaSource(videoMediaSource, audioMediaSource)
            if (state == null && initialPositionMs > 0L) {
                newPlayer.setMediaSource(mergedSource, initialPositionMs)
            } else {
                newPlayer.setMediaSource(mergedSource)
            }
        } else {
            if (state == null && initialPositionMs > 0L) {
                newPlayer.setMediaItem(mediaItem, initialPositionMs)
            } else {
                newPlayer.setMediaItem(mediaItem)
            }
        }
        surface?.let { newPlayer.setVideoSurface(it) }
        if (state != null) {
            newPlayer.seekTo(state.positionMs)
            newPlayer.playWhenReady = state.playWhenReady
        }
        newPlayer.prepare()
        player = newPlayer
        lastCreateDurationMs = (System.nanoTime() - createStartNs) / 1_000_000L
        logInfo(
            "prepare playerId=$playerId source=$sourceDebugId createMs=$lastCreateDurationMs",
        )
    }

    private fun releaseExoPlayer(target: ExoPlayer, reason: String) {
        val releaseStartNs = System.nanoTime()
        runCatching {
            target.removeListener(this)
            target.removeAnalyticsListener(this)
            target.clearVideoSurface()
            target.release()
        }.onFailure { error ->
            M3u8Log.error(
                "releaseError playerId=$playerId source=$sourceDebugId reason=$reason",
                error,
            )
        }
        val elapsedMs = (System.nanoTime() - releaseStartNs) / 1_000_000L
        lastReleaseDurationMs = elapsedMs
        if (elapsedMs >= SLOW_RELEASE_WARN_MS) {
            M3u8Log.warn(
                "slowRelease playerId=$playerId source=$sourceDebugId reason=$reason elapsedMs=$elapsedMs",
            )
        } else {
            logInfo("release playerId=$playerId source=$sourceDebugId reason=$reason elapsedMs=$elapsedMs")
        }
    }

    private fun applySelectedQuality(selector: DefaultTrackSelector? = trackSelector) {
        val currentSelector = selector ?: return
        val builder = currentSelector.buildUponParameters()
        val isAuto = selectedQuality["isAuto"] == true
        val selectedWidth = if (isAuto) {
            0
        } else {
            selectedQuality["width"] as? Int ?: 0
        }
        val selectedHeight = if (isAuto) {
            0
        } else {
            selectedQuality["height"] as? Int ?: 0
        }
        val limit = videoTrackCompatLimit
        val constrainedWidth = constrainedDimension(selectedWidth, limit?.maxWidth)
        val constrainedHeight = constrainedDimension(selectedHeight, limit?.maxHeight)
        builder.clearVideoSizeConstraints()
        builder.clearViewportSizeConstraints()
        if (constrainedWidth > 0 && constrainedHeight > 0) {
            builder.setMaxVideoSize(constrainedWidth, constrainedHeight)
            builder.setExceedVideoConstraintsIfNecessary(true)
        }
        val bitrate = if (isAuto) {
            Int.MAX_VALUE
        } else {
            selectedQuality["bitrate"] as? Int ?: 0
        }
        builder.setMaxVideoBitrate(if (bitrate > 0) bitrate else Int.MAX_VALUE)
        currentSelector.setParameters(builder)
    }

    private fun applySelectedSubtitle(selector: DefaultTrackSelector? = trackSelector) {
        val currentSelector = selector ?: return
        val builder = currentSelector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        val subtitleId = selectedSubtitleId
        if (subtitleId == null) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            currentSelector.setParameters(builder)
            return
        }
        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
        val override = textTrackOverride(subtitleId)
        if (override != null) {
            builder.setOverrideForType(override)
        } else {
            val language = selectedSubtitle?.get("language") as? String
            if (!language.isNullOrBlank()) {
                builder.setPreferredTextLanguage(language)
            }
        }
        currentSelector.setParameters(builder)
    }

    private fun textTrackOverride(subtitleId: String): TrackSelectionOverride? {
        val currentPlayer = player ?: return null
        for (group in currentPlayer.currentTracks.groups) {
            if (group.type() != C.TRACK_TYPE_TEXT) {
                continue
            }
            for (index in 0 until group.length) {
                val track = subtitlePayload(group, index)
                if (track["id"] == subtitleId && group.isTrackSupported(index, true)) {
                    return TrackSelectionOverride(group.mediaTrackGroup, index)
                }
            }
        }
        return null
    }

    private fun mergeTextTracks(tracks: Tracks) {
        val merged = linkedMapOf<String, Map<String, Any?>>()
        for (subtitle in normalizeExternalSubtitles(externalSubtitles)) {
            merged[subtitle["id"] as String] = subtitle
        }
        for (group in tracks.groups) {
            if (group.type() != C.TRACK_TYPE_TEXT) {
                continue
            }
            for (index in 0 until group.length) {
                if (!group.isTrackSupported(index, true)) {
                    continue
                }
                val subtitle = subtitlePayload(group, index)
                merged[subtitle["id"] as String] = subtitle
            }
        }
        availableSubtitles = merged.values.toList()
    }

    private fun subtitlePayload(group: Tracks.Group, index: Int): Map<String, Any?> {
        val format = group.getTrackFormat(index)
        val id = format.id?.takeIf { it.isNotBlank() }
            ?: "text:${format.language ?: "und"}:$index"
        val label = format.label?.takeIf { it.isNotBlank() }
            ?: format.language?.takeIf { it.isNotBlank() }
            ?: "Subtitle ${index + 1}"
        return mapOf(
            "id" to id,
            "label" to label,
            "language" to format.language,
            "url" to null,
            "mimeType" to format.sampleMimeType,
            "headers" to emptyMap<String, String>(),
        )
    }

    private fun Tracks.Group.type(): Int {
        return getTrackFormat(0).sampleMimeType?.let { MimeTypes.getTrackType(it) }
            ?: mediaTrackGroup.type
    }

    private fun subtitleConfiguration(subtitle: Map<String, Any?>): MediaItem.SubtitleConfiguration? {
        val subtitleUrl = subtitle["url"] as? String ?: return null
        val builder = MediaItem.SubtitleConfiguration.Builder(Uri.parse(subtitleUrl))
            .setId(subtitle["id"] as? String)
            .setLabel(subtitle["label"] as? String)
            .setLanguage(subtitle["language"] as? String)
            .setMimeType((subtitle["mimeType"] as? String) ?: MimeTypes.TEXT_VTT)
        return builder.build()
    }

    private fun normalizeExternalSubtitles(subtitles: List<Map<String, Any?>>): List<Map<String, Any?>> {
        return subtitles.mapIndexedNotNull { index, subtitle ->
            val id = (subtitle["id"] as? String)?.takeIf { it.isNotBlank() }
                ?: (subtitle["language"] as? String)?.takeIf { it.isNotBlank() }
                ?: "external:$index"
            val label = (subtitle["label"] as? String)?.takeIf { it.isNotBlank() }
                ?: (subtitle["language"] as? String)?.takeIf { it.isNotBlank() }
                ?: "Subtitle ${index + 1}"
            mapOf(
                "id" to id,
                "label" to label,
                "language" to (subtitle["language"] as? String),
                "url" to (subtitle["url"] as? String),
                "mimeType" to ((subtitle["mimeType"] as? String) ?: MimeTypes.TEXT_VTT),
                "headers" to ((subtitle["headers"] as? Map<*, *>) ?: emptyMap<Any, Any>())
                    .mapKeys { it.key.toString() }
                    .mapValues { it.value.toString() },
            )
        }.distinctBy { it["id"] }
    }

    private fun applySelectedAudioTrack(selector: DefaultTrackSelector? = trackSelector) {
        val currentSelector = selector ?: return
        val builder = currentSelector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
        val audioTrackId = selectedAudioTrackId
        if (audioTrackId == null) {
            currentSelector.setParameters(builder)
            return
        }
        val override = audioTrackOverride(audioTrackId)
        if (override != null) {
            builder.setOverrideForType(override)
        } else {
            val language = selectedAudioTrack?.get("language") as? String
            if (!language.isNullOrBlank()) {
                builder.setPreferredAudioLanguage(language)
            }
        }
        currentSelector.setParameters(builder)
    }

    private fun audioTrackOverride(audioTrackId: String): TrackSelectionOverride? {
        val currentPlayer = player ?: return null
        for (group in currentPlayer.currentTracks.groups) {
            if (group.type() != C.TRACK_TYPE_AUDIO) {
                continue
            }
            for (index in 0 until group.length) {
                val track = audioTrackPayload(group, index)
                if (track["id"] == audioTrackId && group.isTrackSupported(index, true)) {
                    return TrackSelectionOverride(group.mediaTrackGroup, index)
                }
            }
        }
        return null
    }

    private fun mergeAudioTracks(tracks: Tracks) {
        val merged = linkedMapOf<String, Map<String, Any?>>()
        for (group in tracks.groups) {
            if (group.type() != C.TRACK_TYPE_AUDIO) {
                continue
            }
            for (index in 0 until group.length) {
                if (!group.isTrackSupported(index, true)) {
                    continue
                }
                val track = audioTrackPayload(group, index)
                merged[track["id"] as String] = track
            }
        }
        availableAudioTracks = merged.values.toList()
    }

    private fun audioTrackPayload(group: Tracks.Group, index: Int): Map<String, Any?> {
        val format = group.getTrackFormat(index)
        val id = format.id?.takeIf { it.isNotBlank() }
            ?: "audio:${format.language ?: "und"}:$index"
        val label = format.label?.takeIf { it.isNotBlank() }
            ?: format.language?.takeIf { it.isNotBlank() }
            ?: "Audio ${index + 1}"
        return mapOf(
            "id" to id,
            "label" to label,
            "language" to format.language,
            "url" to null,
            "mimeType" to format.sampleMimeType,
            "headers" to emptyMap<String, String>(),
        )
    }

    private fun constrainedDimension(selected: Int, compatLimit: Int?): Int {
        return when {
            selected > 0 && compatLimit != null -> minOf(selected, compatLimit)
            selected > 0 -> selected
            compatLimit != null -> compatLimit
            else -> 0
        }
    }

    private fun attemptRecovery(reason: String): Boolean {
        if (!recoveryPolicy.isEnabled) {
            return false
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecoveryAtMs < recoveryPolicy.minimumRecoveryIntervalMs) {
            return false
        }
        val lowerQuality = nextLowerQuality() ?: return false
        val currentPlayer = player ?: return false
        val positionMs = currentPlayer.currentPosition.coerceAtLeast(0L)
        val shouldPlay = currentPlayer.playWhenReady
        recoveryCount += 1
        lastRecoveryReason = reason
        lastRecoveredRebufferCount = rebufferCount
        lastRecoveryAtMs = now
        selectedQuality = lowerQuality
        qualitySwitchCount += 1
        logInfo(
            "recover playerId=$playerId source=$sourceDebugId " +
                "reason=$reason quality=${lowerQuality["id"]} positionMs=$positionMs",
        )
        applySelectedQuality()
        currentPlayer.seekTo(positionMs)
        diskCachePrefetcher?.restartFrom(positionMs)
        if (currentPlayer.playbackState == Player.STATE_IDLE) {
            currentPlayer.prepare()
        }
        currentPlayer.playWhenReady = shouldPlay
        sendProgress(force = true, includeFullTracks = true)
        return true
    }

    private fun nextLowerQuality(): Map<String, Any?>? {
        if (availableQualities.isEmpty()) {
            return null
        }
        val isAuto = selectedQuality["isAuto"] == true
        val currentHeight = if (isAuto) {
            player?.videoSize?.height?.takeIf { it > 0 } ?: Int.MAX_VALUE
        } else {
            selectedQuality["height"] as? Int ?: Int.MAX_VALUE
        }
        val currentBitrate = if (isAuto) {
            videoBitrate.takeIf { it > 0 } ?: Int.MAX_VALUE
        } else {
            selectedQuality["bitrate"] as? Int ?: Int.MAX_VALUE
        }
        return availableQualities
            .filter { quality ->
                val height = quality["height"] as? Int ?: 0
                val bitrate = quality["bitrate"] as? Int ?: 0
                (height > 0 || bitrate > 0) && (
                    isAuto ||
                        height < currentHeight ||
                        (height == currentHeight && bitrate < currentBitrate)
                    ) &&
                    (recoveryPolicy.minimumAutoQualityHeight <= 0 ||
                        height <= 0 ||
                        height >= recoveryPolicy.minimumAutoQualityHeight)
            }
            .maxWithOrNull(
                compareBy<Map<String, Any?>> {
                    it["height"] as? Int ?: 0
                }.thenBy {
                    it["bitrate"] as? Int ?: 0
                },
            )
    }

    private fun autoQuality(): Map<String, Any?> {
        return mapOf(
            "id" to "auto",
            "label" to "Auto",
            "width" to 0,
            "height" to 0,
            "bitrate" to 0,
            "isAuto" to true,
        )
    }

    private fun qualityPayload(width: Int, height: Int, bitrate: Int): Map<String, Any?> {
        val label = when {
            height > 0 -> "${height}p"
            bitrate > 0 -> "${bitrate / 1000} Kbps"
            else -> "Unknown"
        }
        val id = when {
            height > 0 -> "${height}p"
            bitrate > 0 -> "${bitrate}bps"
            else -> "unknown"
        }
        return mapOf(
            "id" to id,
            "label" to label,
            "width" to width,
            "height" to height,
            "bitrate" to bitrate,
            "isAuto" to false,
        )
    }

    private fun sendInitialized() {
        val currentPlayer = player ?: return
        val videoSize = currentPlayer.videoSize
        var width = videoSize.width
        var height = videoSize.height
        if (
            videoSize.unappliedRotationDegrees == 90 ||
            videoSize.unappliedRotationDegrees == 270
        ) {
            width = videoSize.height
            height = videoSize.width
        }
        sendEvent(
            fullPlaybackPayload("initialized") + mapOf(
                "width" to width,
                "height" to height,
            ),
        )
    }

    private fun sendPlaybackEvent(event: String) {
        sendEvent(slimPlaybackPayload(event))
    }

    private fun sendProgress(
        force: Boolean = false,
        includeFullTracks: Boolean = false,
    ) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastProgressSentAt < PROGRESS_INTERVAL_MS - 20L) {
            return
        }
        lastProgressSentAt = now
        if (includeFullTracks) {
            lastDiagnosticsSentAt = now
            sendEvent(fullPlaybackPayload("progress"))
            return
        }
        val includeDiagnostics = now - lastDiagnosticsSentAt >= DIAGNOSTICS_INTERVAL_MS
        if (includeDiagnostics) {
            lastDiagnosticsSentAt = now
        }
        sendEvent(slimPlaybackPayload("progress", includeDiagnostics = includeDiagnostics))
    }

    private fun slimPlaybackPayload(
        event: String,
        includeDiagnostics: Boolean = false,
    ): Map<String, Any?> {
        val currentPlayer = player
        val duration = currentPlayer?.duration?.takeIf { it >= 0L } ?: 0L
        val payload = linkedMapOf<String, Any?>(
            "event" to event,
            "position" to (currentPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L),
            "duration" to duration,
            "bufferedPosition" to (currentPlayer?.bufferedPosition?.coerceAtLeast(0L) ?: 0L),
            "hasFirstFrame" to hasFirstFrame,
            "startupTime" to startupTimeMs,
            "rebufferCount" to rebufferCount,
            "rebufferDuration" to currentRebufferDurationMs(),
            "droppedFrames" to droppedFrames,
            "videoBitrate" to videoBitrate,
            "observedBitrate" to observedBitrate,
            "qualitySwitchCount" to qualitySwitchCount,
            "playbackSpeed" to playbackSpeed.toDouble(),
            "volume" to volume.toDouble(),
            "isMuted" to isMuted,
            "recoveryCount" to recoveryCount,
            "lastRecoveryReason" to lastRecoveryReason,
        )
        if (includeDiagnostics) {
            payload["diagnostics"] = playbackDiagnostics()
        }
        return payload
    }

    private fun fullPlaybackPayload(event: String): Map<String, Any?> {
        return slimPlaybackPayload(event, includeDiagnostics = true) + mapOf(
            "availableQualities" to availableQualities,
            "selectedQuality" to selectedQuality,
            "availableSubtitles" to availableSubtitles,
            "selectedSubtitle" to selectedSubtitle,
            "subtitleText" to currentSubtitleText,
            "availableAudioTracks" to availableAudioTracks,
            "selectedAudioTrack" to selectedAudioTrack,
        )
    }

    private fun playbackErrorPayload(
        error: PlaybackException,
        classification: M3u8ErrorClassifier.ErrorClassification,
        details: Map<String, Any?>,
        recoveryAttempted: Boolean,
        recoverySucceeded: Boolean,
    ): Map<String, Any?> {
        return mapOf(
            "code" to error.errorCodeName,
            "message" to (error.message ?: "Playback failed."),
            "category" to classification.category,
            "recoveryAttempted" to recoveryAttempted,
            "recoverySucceeded" to recoverySucceeded,
            "decoderMode" to decoderModeLabel(),
            "details" to details,
        )
    }

    private fun finishRebufferTiming() {
        val startedAtMs = rebufferStartedAtMs
        if (startedAtMs == 0L) {
            return
        }
        rebufferDurationMs += (SystemClock.elapsedRealtime() - startedAtMs)
            .coerceAtLeast(0L)
        rebufferStartedAtMs = 0L
    }

    private fun currentRebufferDurationMs(): Long {
        val startedAtMs = rebufferStartedAtMs
        if (startedAtMs == 0L) {
            return rebufferDurationMs
        }
        return rebufferDurationMs +
            (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L)
    }

    private fun playbackErrorDetails(
        error: PlaybackException,
        classification: M3u8ErrorClassifier.ErrorClassification,
    ): Map<String, Any?> {
        val details = linkedMapOf<String, Any?>(
            "platform" to "android",
            "category" to classification.category,
            "type" to playbackErrorType(error),
            "errorCode" to error.errorCode,
            "errorCodeName" to error.errorCodeName,
            "decoderMode" to decoderModeLabel(),
            "failedHardwareCodec" to (classification.failedCodecName ?: failedHardwareCodec),
            "videoDecoder" to activeVideoDecoderName,
            "httpStatusCode" to classification.httpStatusCode,
            "device" to mapOf(
                "manufacturer" to Build.MANUFACTURER,
                "brand" to Build.BRAND,
                "model" to Build.MODEL,
                "device" to Build.DEVICE,
                "product" to Build.PRODUCT,
                "sdkInt" to Build.VERSION.SDK_INT,
            ),
            "trackCompat" to videoTrackCompatLimit?.description(),
            "diagnostics" to playbackDiagnostics(),
            "cause" to error.cause?.javaClass?.name,
            "causeMessage" to error.cause?.message,
        )
        if (error is ExoPlaybackException) {
            details["rendererName"] = error.rendererName
            details["rendererIndex"] = error.rendererIndex
            details["rendererFormat"] = error.rendererFormat?.toString()
            details["rendererFormatSupport"] = error.rendererFormatSupport
        }
        return details
    }

    private fun playbackErrorType(error: PlaybackException): String {
        return when ((error as? ExoPlaybackException)?.type) {
            ExoPlaybackException.TYPE_SOURCE -> "source"
            ExoPlaybackException.TYPE_RENDERER -> "renderer"
            ExoPlaybackException.TYPE_UNEXPECTED -> "unexpected"
            ExoPlaybackException.TYPE_REMOTE -> "remote"
            else -> "playback"
        }
    }

    private fun logPlayerError(error: PlaybackException, details: Map<String, Any?>) {
        M3u8Log.error(
            "error playerId=$playerId gen=$sourceGeneration source=$sourceDebugId " +
                "category=${details["category"]} type=${details["type"]} code=${details["errorCodeName"]} " +
                "message=${error.message} cause=${details["cause"]} " +
                "causeMessage=${details["causeMessage"]} " +
                "decoderMode=${details["decoderMode"]} failedCodec=${details["failedHardwareCodec"]} " +
                "rendererName=${details["rendererName"]} " +
                "rendererIndex=${details["rendererIndex"]} " +
                "rendererFormat=${details["rendererFormat"]} " +
                "trackCompat=${details["trackCompat"]} " +
                "device=${Build.MANUFACTURER}/${Build.MODEL} sdk=${Build.VERSION.SDK_INT}",
            error,
        )
    }

    private fun logInfo(message: String) {
        M3u8Log.info(message)
    }

    private fun decoderModeLabel(): String = if (useSoftwareDecoder) "software" else "hardware"

    private fun playbackDiagnostics(): Map<String, Any?> {
        val currentPlayer = player
        return mapOf(
            "platform" to "android",
            "sessionId" to playbackSessionId,
            "sourceId" to sourceDebugId,
            "sourceGeneration" to sourceGeneration,
            "sourceType" to resolvedSourceType.platformValue(),
            "hasCacheKey" to !cacheKey.isNullOrBlank(),
            "hasAudioUrl" to (audioUrl != null),
            "hasFirstFrame" to hasFirstFrame,
            "cacheMode" to if (usingDiskCache) "disk" else "direct",
            "decoderMode" to decoderModeLabel(),
            "videoDecoder" to activeVideoDecoderName,
            "failedHardwareCodec" to failedHardwareCodec,
            "createDurationMs" to lastCreateDurationMs,
            "releaseDurationMs" to lastReleaseDurationMs,
            "positionMs" to (currentPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L),
            "durationMs" to (currentPlayer?.duration?.takeIf { it >= 0L } ?: 0L),
            "bufferedPositionMs" to (currentPlayer?.bufferedPosition?.coerceAtLeast(0L) ?: 0L),
            "playWhenReady" to currentPlayer?.playWhenReady,
            "playbackState" to currentPlayer?.playbackState?.name(),
        )
    }

    private fun sendEvent(payload: Map<String, Any?>) {
        val event = HashMap<String, Any?>()
        event["playerId"] = playerId
        event["sourceGeneration"] = sourceGeneration
        event.putAll(payload)
        mainHandler.post {
            if (!disposed) {
                eventSinkProvider()?.success(event)
            }
        }
    }

    private fun runOnPlayback(block: () -> Unit) {
        if (Looper.myLooper() == playbackLooper) {
            block()
        } else {
            playbackHandler.post(block)
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private data class SavedState(
        val positionMs: Long,
        val playWhenReady: Boolean,
    )

    private fun Int.name(): String {
        return when (this) {
            Player.STATE_IDLE -> "idle"
            Player.STATE_BUFFERING -> "buffering"
            Player.STATE_READY -> "ready"
            Player.STATE_ENDED -> "ended"
            else -> "unknown:$this"
        }
    }

    private fun videoTrackCompatLimit(): VideoTrackCompatLimit? {
        if (!isHuaweiP30Android9()) {
            return null
        }
        return VideoTrackCompatLimit(
            name = "huawei_p30_android9_720p",
            maxWidth = 1280,
            maxHeight = 720,
        )
    }

    private fun isHuaweiP30Android9(): Boolean {
        if (
            !Build.MANUFACTURER.equals("HUAWEI", ignoreCase = true) ||
            Build.VERSION.SDK_INT != Build.VERSION_CODES.P
        ) {
            return false
        }
        val deviceName = listOf(Build.MODEL, Build.DEVICE, Build.PRODUCT)
            .joinToString(separator = " ")
            .uppercase()
        return deviceName.contains("P30") ||
            deviceName.contains("ELE-") ||
            deviceName.contains("HWELE")
    }

    private data class VideoTrackCompatLimit(
        val name: String,
        val maxWidth: Int,
        val maxHeight: Int,
    ) {
        fun description(): String {
            return "$name:${maxWidth}x$maxHeight"
        }
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 250L
        const val DIAGNOSTICS_INTERVAL_MS = 5_000L
        const val MIN_BUFFER_MS = 15_000
        const val MAX_BUFFER_MS = 50_000
        const val BUFFER_FOR_PLAYBACK_MS = 1_500
        const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 2_000
        const val RELEASE_TIMEOUT_MS = 2_000L
        const val DETACH_SURFACE_TIMEOUT_MS = 1_000L
        const val SURFACE_CLEANUP_WAIT_MS = 250L
        const val SLOW_RELEASE_WARN_MS = 300L
    }
}
