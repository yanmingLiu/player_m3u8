import 'dart:async';

import 'package:flutter/foundation.dart';

import '../player_m3u8_platform_interface.dart';
import 'm3u8_debug_log.dart';
import 'm3u8_audio_track.dart';
import 'm3u8_player_event.dart';
import 'm3u8_player_value.dart';
import 'm3u8_qoe_snapshot.dart';
import 'm3u8_recovery_policy.dart';
import 'm3u8_source.dart';
import 'm3u8_subtitle_track.dart';

class M3u8PlayerController extends ValueNotifier<M3u8PlayerValue> {
  M3u8PlayerController({PlayerM3u8Platform? platform})
    : _platform = platform ?? PlayerM3u8Platform.instance,
      super(const M3u8PlayerValue());

  final PlayerM3u8Platform _platform;

  int? _playerId;
  M3u8RecoveryPolicy _recoveryPolicy = M3u8RecoveryPolicy.defaults;
  double _playbackSpeed = 1.0;
  double _volume = 1.0;
  bool _isMuted = false;
  StreamSubscription<M3u8PlayerEvent>? _eventSubscription;
  final List<M3u8PlayerEvent> _pendingEvents = <M3u8PlayerEvent>[];
  final StreamController<M3u8QoeSnapshot> _qoeSnapshotController =
      StreamController<M3u8QoeSnapshot>.broadcast();
  Timer? _qoeTimer;
  M3u8PlayerValue _lastQoeValue = const M3u8PlayerValue();
  DateTime? _lastQoeSampleAt;
  M3u8Source? _source;
  List<M3u8SubtitleTrack> _subtitles = const <M3u8SubtitleTrack>[];
  String? _selectedSubtitleId;
  String? _selectedAudioTrackId;
  bool _wasPlayingBeforeLastError = false;
  bool _disposed = false;
  int _sourceGeneration = 0;
  bool _initializing = false;
  final List<Map<String, Object?>> _commandHistory = <Map<String, Object?>>[];

  int? get playerId => _playerId;

  int get sourceGeneration => _sourceGeneration;

  List<Map<String, Object?>> get commandHistory =>
      List<Map<String, Object?>>.unmodifiable(_commandHistory);

  M3u8RecoveryPolicy get recoveryPolicy => _recoveryPolicy;

  M3u8Source? get source => _source;

  double get playbackSpeed => _playbackSpeed;

  double get volume => _volume;

  bool get isMuted => _isMuted;

  Stream<M3u8QoeSnapshot> get qoeSnapshots => _qoeSnapshotController.stream;

  bool get isInitialized => _playerId != null && value.isInitialized;

  void startQoeSampling({
    Duration interval = const Duration(seconds: 5),
    bool emitImmediately = false,
  }) {
    _debugAssertNotDisposed();
    if (interval <= Duration.zero) {
      throw ArgumentError.value(
        interval,
        'interval',
        'Must be greater than zero.',
      );
    }
    stopQoeSampling();
    _lastQoeValue = value;
    _lastQoeSampleAt = DateTime.now();
    if (emitImmediately) {
      _emitQoeSnapshot();
    }
    _qoeTimer = Timer.periodic(interval, (_) => _emitQoeSnapshot());
  }

  void stopQoeSampling() {
    _qoeTimer?.cancel();
    _qoeTimer = null;
    _lastQoeSampleAt = null;
  }

  void _resetQoeBaseline() {
    _lastQoeValue = value;
    if (_qoeTimer != null) {
      _lastQoeSampleAt = DateTime.now();
    }
  }

  Future<void> initialize({
    required M3u8Source source,
    bool autoPlay = false,
    M3u8RecoveryPolicy recoveryPolicy = M3u8RecoveryPolicy.defaults,
    Duration initialPosition = Duration.zero,
    double playbackSpeed = 1.0,
    double volume = 1.0,
    bool isMuted = false,
    List<M3u8SubtitleTrack> subtitles = const <M3u8SubtitleTrack>[],
    String? selectedSubtitleId,
    String? selectedAudioTrackId,
  }) async {
    _debugAssertNotDisposed();
    if (_playerId != null || _initializing) {
      throw StateError('M3u8PlayerController is already initialized.');
    }
    recoveryPolicy.debugAssertValid();
    _debugAssertValidPosition(initialPosition);
    _debugAssertValidPlaybackSpeed(playbackSpeed);
    _debugAssertValidVolume(volume);
    final generation = ++_sourceGeneration;
    final startedAtMs = DateTime.now().millisecondsSinceEpoch;
    final stopwatch = Stopwatch()..start();
    _initializing = true;
    _recoveryPolicy = recoveryPolicy;
    _playbackSpeed = playbackSpeed;
    _volume = volume;
    _isMuted = isMuted;
    _source = source;
    _subtitles = List<M3u8SubtitleTrack>.unmodifiable(subtitles);
    _selectedSubtitleId = selectedSubtitleId;
    _selectedAudioTrackId = selectedAudioTrackId;
    try {
      final completed = await _createSource(
        source,
        generation: generation,
        autoPlay: autoPlay,
        initialPosition: initialPosition,
        subtitles: subtitles,
        selectedSubtitleId: selectedSubtitleId,
      );
      _recordCommand(
        command: 'initialize',
        source: source,
        generation: generation,
        startedAtMs: startedAtMs,
        elapsedMs: stopwatch.elapsedMilliseconds,
        status: completed ? 'completed' : 'superseded',
      );
    } catch (error) {
      _recordCommand(
        command: 'initialize',
        source: source,
        generation: generation,
        startedAtMs: startedAtMs,
        elapsedMs: stopwatch.elapsedMilliseconds,
        status: 'failed',
        errorCategory: _errorCategoryFromObject(error),
      );
      rethrow;
    } finally {
      if (generation == _sourceGeneration) {
        _initializing = false;
      }
    }
  }

  Future<void> setSource(
    M3u8Source source, {
    bool autoPlay = false,
    M3u8RecoveryPolicy? recoveryPolicy,
    Duration initialPosition = Duration.zero,
    double? playbackSpeed,
    double? volume,
    bool? isMuted,
    List<M3u8SubtitleTrack> subtitles = const <M3u8SubtitleTrack>[],
    String? selectedSubtitleId,
    String? selectedAudioTrackId,
  }) async {
    _debugAssertNotDisposed();
    _debugAssertValidPosition(initialPosition);
    if (playbackSpeed != null) {
      _debugAssertValidPlaybackSpeed(playbackSpeed);
    }
    if (volume != null) {
      _debugAssertValidVolume(volume);
    }
    if (recoveryPolicy != null) {
      recoveryPolicy.debugAssertValid();
    }
    final generation = ++_sourceGeneration;
    final startedAtMs = DateTime.now().millisecondsSinceEpoch;
    final stopwatch = Stopwatch()..start();
    _initializing = false;
    final previousPlayerId = _playerId;
    _playerId = null;
    _pendingEvents.clear();
    value = const M3u8PlayerValue();
    _resetQoeBaseline();
    if (recoveryPolicy != null) {
      _recoveryPolicy = recoveryPolicy;
    }
    if (playbackSpeed != null) {
      _playbackSpeed = playbackSpeed;
    }
    if (volume != null) {
      _volume = volume;
    }
    if (isMuted != null) {
      _isMuted = isMuted;
    }
    _source = source;
    _subtitles = List<M3u8SubtitleTrack>.unmodifiable(subtitles);
    _selectedSubtitleId = selectedSubtitleId;
    _selectedAudioTrackId = selectedAudioTrackId;
    if (previousPlayerId != null) {
      await _platform.disposePlayer(previousPlayerId);
      if (_disposed || generation != _sourceGeneration) {
        _recordCommand(
          command: 'setSource',
          source: source,
          generation: generation,
          startedAtMs: startedAtMs,
          elapsedMs: stopwatch.elapsedMilliseconds,
          status: 'superseded',
        );
        return;
      }
    }
    try {
      final completed = await _createSource(
        source,
        generation: generation,
        autoPlay: autoPlay,
        initialPosition: initialPosition,
        subtitles: subtitles,
        selectedSubtitleId: selectedSubtitleId,
      );
      _recordCommand(
        command: 'setSource',
        source: source,
        generation: generation,
        startedAtMs: startedAtMs,
        elapsedMs: stopwatch.elapsedMilliseconds,
        status: completed ? 'completed' : 'superseded',
      );
    } catch (error) {
      _recordCommand(
        command: 'setSource',
        source: source,
        generation: generation,
        startedAtMs: startedAtMs,
        elapsedMs: stopwatch.elapsedMilliseconds,
        status: 'failed',
        errorCategory: _errorCategoryFromObject(error),
      );
      rethrow;
    }
  }

  Future<void> play() async {
    _debugAssertNotDisposed();
    final playerId = _requirePlayerId();
    await _platform.play(playerId);
  }

  Future<void> pause() async {
    _debugAssertNotDisposed();
    final playerId = _requirePlayerId();
    await _platform.pause(playerId);
  }

  Future<void> seekTo(Duration position) async {
    _debugAssertNotDisposed();
    _debugAssertValidPosition(position);
    final playerId = _requirePlayerId();
    await _platform.seekTo(playerId, position);
  }

  Future<void> seekBy(Duration offset) {
    _debugAssertNotDisposed();
    final duration = value.duration;
    final target = value.position + offset;
    if (target <= Duration.zero) {
      return seekTo(Duration.zero);
    }
    if (duration > Duration.zero && target > duration) {
      return seekTo(duration);
    }
    return seekTo(target);
  }

  Future<void> setQuality(M3u8Quality quality) async {
    _debugAssertNotDisposed();
    final playerId = _requirePlayerId();
    await _platform.setQuality(playerId, quality);
    value = value.copyWith(selectedQuality: quality);
  }

  Future<void> setRecoveryPolicy(M3u8RecoveryPolicy recoveryPolicy) async {
    _debugAssertNotDisposed();
    recoveryPolicy.debugAssertValid();
    _recoveryPolicy = recoveryPolicy;
    final playerId = _playerId;
    if (playerId != null) {
      await _platform.setRecoveryPolicy(playerId, recoveryPolicy);
    }
  }

  Future<void> setPlaybackSpeed(double speed) async {
    _debugAssertNotDisposed();
    _debugAssertValidPlaybackSpeed(speed);
    _playbackSpeed = speed;
    final playerId = _requirePlayerId();
    await _platform.setPlaybackSpeed(playerId, speed);
    value = value.copyWith(playbackSpeed: speed);
  }

  Future<void> setVolume(double volume) async {
    _debugAssertNotDisposed();
    _debugAssertValidVolume(volume);
    _volume = volume;
    final playerId = _requirePlayerId();
    await _platform.setVolume(playerId, volume);
    value = value.copyWith(volume: volume);
  }

  Future<void> setMuted(bool isMuted) async {
    _debugAssertNotDisposed();
    _isMuted = isMuted;
    final playerId = _requirePlayerId();
    await _platform.setMuted(playerId, isMuted);
    value = value.copyWith(isMuted: isMuted);
  }

  Future<void> setSubtitle(String? subtitleId) async {
    _debugAssertNotDisposed();
    final playerId = _requirePlayerId();
    await _platform.setSubtitle(playerId, subtitleId);
    _selectedSubtitleId = subtitleId;
    M3u8SubtitleTrack? selectedSubtitle;
    if (subtitleId != null) {
      for (final track in value.availableSubtitles) {
        if (track.id == subtitleId) {
          selectedSubtitle = track;
          break;
        }
      }
    }
    value = value.copyWith(
      selectedSubtitle: selectedSubtitle,
      subtitleText: subtitleId == null ? '' : null,
    );
  }

  Future<void> clearSubtitle() => setSubtitle(null);

  Future<void> setAudioTrack(String? audioTrackId) async {
    _debugAssertNotDisposed();
    final playerId = _requirePlayerId();
    await _platform.setAudioTrack(playerId, audioTrackId);
    _selectedAudioTrackId = audioTrackId;
    M3u8AudioTrack? selectedAudioTrack;
    if (audioTrackId != null) {
      for (final track in value.availableAudioTracks) {
        if (track.id == audioTrackId) {
          selectedAudioTrack = track;
          break;
        }
      }
    }
    value = value.copyWith(selectedAudioTrack: selectedAudioTrack);
  }

  Future<void> clearAudioTrack() => setAudioTrack(null);

  Future<void> retry({bool? autoPlay, Duration? initialPosition}) async {
    _debugAssertNotDisposed();
    final source = _source;
    if (source == null) {
      throw StateError('M3u8PlayerController has no source to retry.');
    }
    final retryPosition = initialPosition ?? value.position;
    final shouldResumePlayback = value.isPlaying || _wasPlayingBeforeLastError;
    _debugAssertValidPosition(retryPosition);
    final generation = ++_sourceGeneration;
    final startedAtMs = DateTime.now().millisecondsSinceEpoch;
    final stopwatch = Stopwatch()..start();
    _initializing = false;
    final previousPlayerId = _playerId;
    _playerId = null;
    _pendingEvents.clear();
    value = value.copyWith(
      isInitialized: false,
      hasFirstFrame: false,
      isPlaying: false,
      isBuffering: true,
      isCompleted: false,
      error: null,
    );
    _resetQoeBaseline();
    if (previousPlayerId != null) {
      await _platform.disposePlayer(previousPlayerId);
      if (_disposed || generation != _sourceGeneration) {
        _recordCommand(
          command: 'retry',
          source: source,
          generation: generation,
          startedAtMs: startedAtMs,
          elapsedMs: stopwatch.elapsedMilliseconds,
          status: 'superseded',
        );
        return;
      }
    }
    try {
      final completed = await _createSource(
        source,
        generation: generation,
        autoPlay: autoPlay ?? shouldResumePlayback,
        initialPosition: retryPosition,
        subtitles: _subtitles,
        selectedSubtitleId: _selectedSubtitleId,
      );
      _recordCommand(
        command: 'retry',
        source: source,
        generation: generation,
        startedAtMs: startedAtMs,
        elapsedMs: stopwatch.elapsedMilliseconds,
        status: completed ? 'completed' : 'superseded',
      );
    } catch (error) {
      _recordCommand(
        command: 'retry',
        source: source,
        generation: generation,
        startedAtMs: startedAtMs,
        elapsedMs: stopwatch.elapsedMilliseconds,
        status: 'failed',
        errorCategory: _errorCategoryFromObject(error),
      );
      rethrow;
    }
  }

  @override
  void dispose() {
    if (_disposed) {
      return;
    }
    _disposed = true;
    stopQoeSampling();
    final playerId = _playerId;
    _playerId = null;
    unawaited(_eventSubscription?.cancel());
    _eventSubscription = null;
    _pendingEvents.clear();
    unawaited(_qoeSnapshotController.close());
    if (playerId != null) {
      unawaited(_platform.disposePlayer(playerId));
    }
    super.dispose();
  }

  Future<bool> _createSource(
    M3u8Source source, {
    required int generation,
    required bool autoPlay,
    required Duration initialPosition,
    required List<M3u8SubtitleTrack> subtitles,
    required String? selectedSubtitleId,
  }) async {
    if (_disposed || generation != _sourceGeneration) {
      return false;
    }
    _ensureEventSubscription();
    try {
      final playerId = await _platform.create(
        source: source,
        recoveryPolicy: _recoveryPolicy,
        initialPosition: initialPosition,
        playbackSpeed: _playbackSpeed,
        volume: _volume,
        isMuted: _isMuted,
        subtitles: subtitles,
        selectedSubtitleId: selectedSubtitleId,
        selectedAudioTrackId: _selectedAudioTrackId,
        sourceGeneration: generation,
      );
      if (_disposed || generation != _sourceGeneration) {
        await _platform.disposePlayer(playerId);
        return false;
      }
      _playerId = playerId;
      _flushPendingEventsFor(playerId, generation);
    } catch (_) {
      if (generation == _sourceGeneration && _playerId == null) {
        final subscription = _eventSubscription;
        _eventSubscription = null;
        await subscription?.cancel();
      }
      if (_disposed || generation != _sourceGeneration) {
        return false;
      }
      rethrow;
    }
    if (autoPlay && !_disposed && generation == _sourceGeneration) {
      await play();
    }
    return !_disposed && generation == _sourceGeneration;
  }

  void _ensureEventSubscription() {
    if (_eventSubscription != null) {
      return;
    }
    _eventSubscription = _platform.events.listen((M3u8PlayerEvent event) {
      if (event.sourceGeneration != null &&
          event.sourceGeneration! > 0 &&
          event.sourceGeneration != _sourceGeneration) {
        return;
      }
      final playerId = _playerId;
      if (playerId == null) {
        _pendingEvents.add(event);
      } else if (event.playerId == playerId) {
        _handleEvent(event);
      }
    });
  }

  void _flushPendingEventsFor(int playerId, int generation) {
    final pendingEvents = List<M3u8PlayerEvent>.of(_pendingEvents);
    _pendingEvents.clear();
    for (final event in pendingEvents) {
      if (event.sourceGeneration != null &&
          event.sourceGeneration! > 0 &&
          event.sourceGeneration != generation) {
        continue;
      }
      if (event.playerId == playerId) {
        _handleEvent(event);
      }
    }
  }

  void _handleEvent(M3u8PlayerEvent event) {
    if (_disposed) {
      return;
    }
    final diskCachePosition = _diskCachePositionFor(event);
    final diskCacheStartPosition = event.diskCacheStartPosition;
    final nextValue = switch (event.type) {
      M3u8PlayerEventType.initialized => _copyWithEventMetrics(
        event,
        value.copyWith(
          isInitialized: true,
          isBuffering: false,
          isCompleted: false,
          duration: event.duration,
          bufferedPosition: event.bufferedPosition,
          diskCacheStartPosition: diskCacheStartPosition,
          diskCachePosition: diskCachePosition,
          diskCachePercent: event.diskCachePercent,
          isDiskCacheComplete: event.isDiskCacheComplete,
          size: event.size,
          error: null,
        ),
      ),
      M3u8PlayerEventType.firstFrame => _copyWithEventMetrics(
        event,
        value.copyWith(
          hasFirstFrame: event.hasFirstFrame ?? true,
          position: event.position,
          duration: event.duration,
          bufferedPosition: event.bufferedPosition,
          diskCacheStartPosition: diskCacheStartPosition,
          diskCachePosition: diskCachePosition,
          diskCachePercent: event.diskCachePercent,
          isDiskCacheComplete: event.isDiskCacheComplete,
          size: event.size,
        ),
      ),
      M3u8PlayerEventType.buffering => _copyWithEventMetrics(
        event,
        value.copyWith(
          isBuffering: true,
          position: event.position,
          duration: event.duration,
          bufferedPosition: event.bufferedPosition,
          diskCacheStartPosition: diskCacheStartPosition,
          diskCachePosition: diskCachePosition,
          diskCachePercent: event.diskCachePercent,
          isDiskCacheComplete: event.isDiskCacheComplete,
        ),
      ),
      M3u8PlayerEventType.progress => _copyWithEventMetrics(
        event,
        value.copyWith(
          position: event.position,
          duration: event.duration,
          bufferedPosition: event.bufferedPosition,
          diskCacheStartPosition: diskCacheStartPosition,
          diskCachePosition: diskCachePosition,
          diskCachePercent: event.diskCachePercent,
          isDiskCacheComplete: event.isDiskCacheComplete,
        ),
      ),
      M3u8PlayerEventType.playing => _copyWithEventMetrics(
        event,
        value.copyWith(
          isPlaying: true,
          isBuffering: false,
          isCompleted: false,
          position: event.position,
          duration: event.duration,
          bufferedPosition: event.bufferedPosition,
          diskCacheStartPosition: diskCacheStartPosition,
          diskCachePosition: diskCachePosition,
          diskCachePercent: event.diskCachePercent,
          isDiskCacheComplete: event.isDiskCacheComplete,
          error: null,
        ),
      ),
      M3u8PlayerEventType.paused => _copyWithEventMetrics(
        event,
        value.copyWith(
          isPlaying: false,
          isBuffering: false,
          position: event.position,
          duration: event.duration,
          bufferedPosition: event.bufferedPosition,
          diskCacheStartPosition: diskCacheStartPosition,
          diskCachePosition: diskCachePosition,
          diskCachePercent: event.diskCachePercent,
          isDiskCacheComplete: event.isDiskCacheComplete,
        ),
      ),
      M3u8PlayerEventType.completed => _copyWithEventMetrics(
        event,
        value.copyWith(
          isPlaying: false,
          isBuffering: false,
          isCompleted: true,
          position: event.position ?? value.duration,
          duration: event.duration,
          bufferedPosition: event.bufferedPosition,
          diskCacheStartPosition: diskCacheStartPosition,
          diskCachePosition: diskCachePosition,
          diskCachePercent: event.diskCachePercent,
          isDiskCacheComplete: event.isDiskCacheComplete,
        ),
      ),
      M3u8PlayerEventType.diskCache => _copyWithEventMetrics(
        event,
        value.copyWith(
          duration: value.duration == Duration.zero ? event.duration : null,
          diskCacheStartPosition: diskCacheStartPosition,
          diskCachePosition: diskCachePosition,
          diskCachePercent: event.diskCachePercent,
          isDiskCacheComplete: event.isDiskCacheComplete,
        ),
      ),
      M3u8PlayerEventType.error => _copyWithEventMetrics(
        event,
        value.copyWith(
          isPlaying: false,
          isBuffering: false,
          error:
              event.error ??
              const M3u8PlayerError(
                code: 'player_error',
                message: 'Playback failed.',
              ),
        ),
      ),
    };
    if (event.type == M3u8PlayerEventType.error) {
      debugLogPlayerError(
        context: 'playback',
        error:
            event.error ??
            const M3u8PlayerError(
              code: 'player_error',
              message: 'Playback failed.',
            ),
        diagnostics: event.diagnostics ?? const <String, Object?>{},
      );
      _wasPlayingBeforeLastError = value.isPlaying;
    } else if (event.type == M3u8PlayerEventType.playing ||
        event.type == M3u8PlayerEventType.paused ||
        event.type == M3u8PlayerEventType.initialized) {
      _wasPlayingBeforeLastError = false;
    }
    value = nextValue;
  }

  void _emitQoeSnapshot() {
    if (_disposed || _qoeSnapshotController.isClosed) {
      return;
    }
    final playerId = _playerId;
    if (playerId == null) {
      _lastQoeValue = value;
      _lastQoeSampleAt = DateTime.now();
      return;
    }
    final now = DateTime.now();
    final startedAt = _lastQoeSampleAt ?? now;
    final snapshot = M3u8QoeSnapshot.fromValues(
      playerId: playerId,
      startedAt: startedAt,
      endedAt: now,
      previous: _lastQoeValue,
      current: value,
    );
    _lastQoeValue = value;
    _lastQoeSampleAt = now;
    _qoeSnapshotController.add(snapshot);
  }

  M3u8PlayerValue _copyWithEventMetrics(
    M3u8PlayerEvent event,
    M3u8PlayerValue base,
  ) {
    var updated = base.copyWith(
      hasFirstFrame: event.hasFirstFrame,
      startupTime: event.startupTime,
      rebufferCount: event.rebufferCount,
      rebufferDuration: event.rebufferDuration,
      droppedFrames: event.droppedFrames,
      videoBitrate: event.videoBitrate,
      observedBitrate: event.observedBitrate,
      qualitySwitchCount: event.qualitySwitchCount,
      availableQualities: event.availableQualities,
      selectedQuality: event.selectedQuality,
      playbackSpeed: event.playbackSpeed,
      volume: event.volume,
      isMuted: event.isMuted,
      availableSubtitles: event.availableSubtitles,
      subtitleText: event.subtitleText,
      availableAudioTracks: event.availableAudioTracks,
      recoveryCount: event.recoveryCount,
      lastRecoveryReason: event.lastRecoveryReason,
      diagnostics: event.diagnostics,
    );
    if (event.hasSelectedSubtitle) {
      updated = updated.copyWith(selectedSubtitle: event.selectedSubtitle);
    }
    if (event.hasSelectedAudioTrack) {
      updated = updated.copyWith(selectedAudioTrack: event.selectedAudioTrack);
    }
    return updated;
  }

  void _recordCommand({
    required String command,
    required M3u8Source source,
    required int generation,
    required int startedAtMs,
    required int elapsedMs,
    required String status,
    String? errorCategory,
  }) {
    const maxHistoryLength = 20;
    if (_commandHistory.length >= maxHistoryLength) {
      _commandHistory.removeAt(0);
    }
    _commandHistory.add(<String, Object?>{
      'command': command,
      'sourceId':
          source.cacheKey ?? source.videoUrl.hashCode.toRadixString(16),
      'generation': generation,
      'startedAtMs': startedAtMs,
      'endedAtMs': DateTime.now().millisecondsSinceEpoch,
      'elapsedMs': elapsedMs,
      'playerState': value.isPlaying
          ? 'playing'
          : (value.isBuffering
                ? 'buffering'
                : (value.isInitialized ? 'ready' : 'idle')),
      'hasFirstFrame': value.hasFirstFrame,
      'bufferedPositionMs': value.bufferedPosition.inMilliseconds,
      'status': status,
      'errorCategory': ?errorCategory,
    });
  }

  String _errorCategoryFromObject(Object error) {
    if (error is PlayerM3u8PlatformException) {
      final details = error.details;
      if (details is Map && details['category'] is String) {
        return details['category'] as String;
      }
      return error.code;
    }
    return M3u8ErrorCategory.unknown.platformValue;
  }

  Duration? _diskCachePositionFor(M3u8PlayerEvent event) {
    final diskCachePosition = event.diskCachePosition;
    if (diskCachePosition != null) {
      return diskCachePosition;
    }
    final percent = event.diskCachePercent;
    final durationMs = value.duration.inMilliseconds;
    if (percent == null || durationMs <= 0) {
      return null;
    }
    final normalizedPercent = percent.clamp(0.0, 100.0);
    return Duration(
      milliseconds: (durationMs * normalizedPercent / 100.0).round(),
    );
  }

  int _requirePlayerId() {
    final playerId = _playerId;
    if (playerId == null) {
      throw StateError('M3u8PlayerController has not been initialized.');
    }
    return playerId;
  }

  void _debugAssertNotDisposed() {
    if (_disposed) {
      throw StateError('M3u8PlayerController has been disposed.');
    }
  }

  void _debugAssertValidPosition(Duration position) {
    if (position < Duration.zero) {
      throw ArgumentError.value(
        position,
        'position',
        'Must be greater than or equal to zero.',
      );
    }
  }

  void _debugAssertValidPlaybackSpeed(double speed) {
    if (speed < 0.25 || speed > 2.0 || speed.isNaN || speed.isInfinite) {
      throw ArgumentError.value(
        speed,
        'speed',
        'Must be finite and between 0.25 and 2.0.',
      );
    }
  }

  void _debugAssertValidVolume(double volume) {
    if (volume < 0 || volume > 1 || volume.isNaN || volume.isInfinite) {
      throw ArgumentError.value(
        volume,
        'volume',
        'Must be finite and between 0.0 and 1.0.',
      );
    }
  }
}
