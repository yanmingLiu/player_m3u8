import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'player_m3u8_platform_interface.dart';
import 'src/m3u8_cache_event.dart';
import 'src/m3u8_cache_info.dart';
import 'src/m3u8_cache_task.dart';
import 'src/m3u8_debug_log.dart';
import 'src/m3u8_player_event.dart';
import 'src/m3u8_player_value.dart';
import 'src/m3u8_recovery_policy.dart';
import 'src/m3u8_source.dart';
import 'src/m3u8_source_kind.dart';
import 'src/m3u8_subtitle_track.dart';

class MethodChannelPlayerM3u8 extends PlayerM3u8Platform {
  @visibleForTesting
  final MethodChannel methodChannel;

  @visibleForTesting
  final EventChannel eventChannel;

  @visibleForTesting
  final EventChannel cacheEventChannel;

  Stream<M3u8PlayerEvent>? _events;
  Stream<M3u8CacheEvent>? _cacheEvents;

  MethodChannelPlayerM3u8({
    MethodChannel? methodChannel,
    EventChannel? eventChannel,
    EventChannel? cacheEventChannel,
  }) : methodChannel =
           methodChannel ?? const MethodChannel('player_m3u8/methods'),
       eventChannel = eventChannel ?? const EventChannel('player_m3u8/events'),
       cacheEventChannel =
           cacheEventChannel ?? const EventChannel('player_m3u8/cache_events');

  @override
  Stream<M3u8PlayerEvent> get events {
    return _events ??= eventChannel
        .receiveBroadcastStream()
        .where((Object? event) => event is Map)
        .map((Object? event) {
          final raw = Map<Object?, Object?>.from(event! as Map);
          return M3u8PlayerEvent.fromMap(raw);
        });
  }

  @override
  Stream<M3u8CacheEvent> get cacheEvents {
    return _cacheEvents ??= cacheEventChannel
        .receiveBroadcastStream()
        .where((Object? event) => event is Map)
        .map((Object? event) {
          final raw = Map<Object?, Object?>.from(event! as Map);
          final cacheEvent = M3u8CacheEvent.fromMap(raw);
          final error = cacheEvent.error;
          if (cacheEvent.type == M3u8CacheEventType.error && error != null) {
            debugLogPlayerError(
              context: 'cache:${cacheEvent.taskId}',
              error: error,
              diagnostics: <String, Object?>{
                'url': cacheEvent.url,
                'owner': cacheEvent.owner.name,
                'sourceType': cacheEvent.sourceType.platformValue,
                'status': cacheEvent.status.name,
                'currentUrl': cacheEvent.currentUrl,
                'retryCount': cacheEvent.retryCount,
                'segmentIndex': cacheEvent.segmentIndex,
                'segmentCount': cacheEvent.segmentCount,
              },
            );
          }
          return cacheEvent;
        });
  }

  @override
  Future<int> create({
    required M3u8Source source,
    M3u8RecoveryPolicy recoveryPolicy = M3u8RecoveryPolicy.defaults,
    Duration initialPosition = Duration.zero,
    double playbackSpeed = 1.0,
    double volume = 1.0,
    bool isMuted = false,
    List<M3u8SubtitleTrack> subtitles = const <M3u8SubtitleTrack>[],
    String? selectedSubtitleId,
    String? selectedAudioTrackId,
    int? sourceGeneration,
  }) async {
    recoveryPolicy.debugAssertValid();
    _debugAssertValidPosition(initialPosition);
    _debugAssertValidPlaybackSpeed(playbackSpeed);
    _debugAssertValidVolume(volume);
    try {
      final arguments = <String, Object?>{
        'videoUrl': source.videoUrl,
        'audioUrl': source.audioUrl,
        'videoHeaders': source.videoHeaders,
        'audioHeaders': source.effectiveAudioHeaders,
        'sourceType': source.sourceType.platformValue,
        'cacheKey': source.cacheKey,
        'recoveryPolicy': recoveryPolicy.toMap(),
        'initialPosition': initialPosition.inMilliseconds,
        'playbackSpeed': playbackSpeed,
        'volume': volume,
        'isMuted': isMuted,
        'subtitles': subtitles.map((track) => track.toMap()).toList(),
        'selectedSubtitleId': selectedSubtitleId,
        'selectedAudioTrackId': selectedAudioTrackId,
      };
      if (sourceGeneration != null) {
        arguments['sourceGeneration'] = sourceGeneration;
      }
      if (source.sourceKind != M3u8SourceKind.network) {
        arguments['sourceKind'] = source.sourceKind.name;
        arguments['package'] = source.package;
      }
      final playerId = await methodChannel.invokeMethod<int>(
        'create',
        arguments,
      );
      if (playerId == null) {
        throw PlayerM3u8PlatformException(
          'invalid_player_id',
          'Platform returned a null player id.',
        );
      }
      return playerId;
    } on PlatformException catch (error) {
      throw _mapPlatformException('create', error);
    }
  }

  @override
  Future<void> play(int playerId) => _invokeVoid('play', playerId);

  @override
  Future<void> pause(int playerId) => _invokeVoid('pause', playerId);

  @override
  Future<void> seekTo(int playerId, Duration position) async {
    _debugAssertValidPosition(position);
    try {
      await methodChannel.invokeMethod<void>('seekTo', {
        'playerId': playerId,
        'position': position.inMilliseconds,
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('seekTo', error);
    }
  }

  @override
  Future<void> disposePlayer(int playerId) => _invokeVoid('dispose', playerId);

  @override
  Future<void> setQuality(int playerId, M3u8Quality quality) async {
    try {
      await methodChannel.invokeMethod<void>('setQuality', {
        'playerId': playerId,
        'quality': quality.toMap(),
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('setQuality', error);
    }
  }

  @override
  Future<void> setRecoveryPolicy(
    int playerId,
    M3u8RecoveryPolicy recoveryPolicy,
  ) async {
    recoveryPolicy.debugAssertValid();
    try {
      await methodChannel.invokeMethod<void>('setRecoveryPolicy', {
        'playerId': playerId,
        'recoveryPolicy': recoveryPolicy.toMap(),
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('setRecoveryPolicy', error);
    }
  }

  @override
  Future<void> setPlaybackSpeed(int playerId, double speed) async {
    _debugAssertValidPlaybackSpeed(speed);
    try {
      await methodChannel.invokeMethod<void>('setPlaybackSpeed', {
        'playerId': playerId,
        'speed': speed,
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('setPlaybackSpeed', error);
    }
  }

  @override
  Future<void> setVolume(int playerId, double volume) async {
    _debugAssertValidVolume(volume);
    try {
      await methodChannel.invokeMethod<void>('setVolume', {
        'playerId': playerId,
        'volume': volume,
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('setVolume', error);
    }
  }

  @override
  Future<void> setMuted(int playerId, bool isMuted) async {
    try {
      await methodChannel.invokeMethod<void>('setMuted', {
        'playerId': playerId,
        'isMuted': isMuted,
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('setMuted', error);
    }
  }

  @override
  Future<double> getScreenBrightness() async {
    try {
      final brightness = await methodChannel.invokeMethod<double>(
        'getScreenBrightness',
      );
      if (brightness == null) {
        throw PlayerM3u8PlatformException(
          'invalid_brightness',
          'Platform returned a null brightness.',
        );
      }
      return brightness.clamp(0.0, 1.0);
    } on PlatformException catch (error) {
      throw _mapPlatformException('getScreenBrightness', error);
    }
  }

  @override
  Future<void> setScreenBrightness(double brightness) async {
    _debugAssertValidBrightness(brightness);
    try {
      await methodChannel.invokeMethod<void>('setScreenBrightness', {
        'brightness': brightness,
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('setScreenBrightness', error);
    }
  }

  @override
  Future<void> setSubtitle(int playerId, String? subtitleId) async {
    try {
      await methodChannel.invokeMethod<void>('setSubtitle', {
        'playerId': playerId,
        'subtitleId': subtitleId,
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('setSubtitle', error);
    }
  }

  @override
  Future<void> setAudioTrack(int playerId, String? audioTrackId) async {
    try {
      await methodChannel.invokeMethod<void>('setAudioTrack', {
        'playerId': playerId,
        'audioTrackId': audioTrackId,
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('setAudioTrack', error);
    }
  }

  @override
  Future<void> configureCache({
    required int maxSizeBytes,
    int maxConcurrentPrecacheTasks = 2,
  }) async {
    try {
      await methodChannel.invokeMethod<void>('configureCache', {
        'maxSizeBytes': maxSizeBytes,
        'maxConcurrentPrecacheTasks': maxConcurrentPrecacheTasks,
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('configureCache', error);
    }
  }

  @override
  Future<void> clearCache() async {
    try {
      await methodChannel.invokeMethod<void>('clearCache');
    } on PlatformException catch (error) {
      throw _mapPlatformException('clearCache', error);
    }
  }

  @override
  Future<M3u8CacheInfo> getCacheInfo() async {
    try {
      final raw = await methodChannel.invokeMapMethod<Object?, Object?>(
        'getCacheInfo',
      );
      if (raw == null) {
        throw PlayerM3u8PlatformException(
          'invalid_cache_info',
          'Platform returned a null cache info payload.',
        );
      }
      return M3u8CacheInfo.fromMap(raw);
    } on PlatformException catch (error) {
      throw _mapPlatformException('getCacheInfo', error);
    }
  }

  @override
  Future<String> precache({
    required M3u8Source source,
    Duration initialPosition = Duration.zero,
    M3u8Quality quality = M3u8Quality.auto,
    int priority = 0,
    int maxRetries = 2,
    Map<String, Object?> metadata = const <String, Object?>{},
  }) async {
    _debugAssertValidPosition(initialPosition);
    if (maxRetries < 0) {
      throw ArgumentError.value(
        maxRetries,
        'maxRetries',
        'Must be greater than or equal to zero.',
      );
    }
    try {
      final arguments = <String, Object?>{
        'videoUrl': source.videoUrl,
        'audioUrl': source.audioUrl,
        'videoHeaders': source.videoHeaders,
        'audioHeaders': source.effectiveAudioHeaders,
        'sourceType': source.sourceType.platformValue,
        'cacheKey': source.cacheKey,
        'initialPosition': initialPosition.inMilliseconds,
        'quality': quality.toMap(),
        'priority': priority,
        'maxRetries': maxRetries,
        'metadata': metadata,
      };
      if (source.sourceKind != M3u8SourceKind.network) {
        arguments['sourceKind'] = source.sourceKind.name;
        arguments['package'] = source.package;
      }
      final taskId = await methodChannel.invokeMethod<String>(
        'precache',
        arguments,
      );
      if (taskId == null || taskId.isEmpty) {
        throw PlayerM3u8PlatformException(
          'invalid_cache_task',
          'Platform returned an invalid cache task id.',
        );
      }
      return taskId;
    } on PlatformException catch (error) {
      throw _mapPlatformException('precache', error);
    }
  }

  @override
  Future<void> cancelPrecache(String taskId) async {
    if (taskId.trim().isEmpty) {
      throw ArgumentError.value(taskId, 'taskId', 'Task id must not be empty.');
    }
    try {
      await methodChannel.invokeMethod<void>('cancelPrecache', {
        'taskId': taskId,
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('cancelPrecache', error);
    }
  }

  @override
  Future<void> pausePrecache(String taskId) async {
    _debugAssertValidTaskId(taskId);
    try {
      await methodChannel.invokeMethod<void>('pausePrecache', {
        'taskId': taskId,
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('pausePrecache', error);
    }
  }

  @override
  Future<void> resumePrecache(String taskId) async {
    _debugAssertValidTaskId(taskId);
    try {
      await methodChannel.invokeMethod<void>('resumePrecache', {
        'taskId': taskId,
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('resumePrecache', error);
    }
  }

  @override
  Future<List<M3u8CacheTask>> cacheTasks() async {
    try {
      final raw = await methodChannel.invokeListMethod<Object?>('cacheTasks');
      return (raw ?? const <Object?>[])
          .whereType<Map>()
          .map(
            (item) => M3u8CacheTask.fromMap(Map<Object?, Object?>.from(item)),
          )
          .toList(growable: false);
    } on PlatformException catch (error) {
      throw _mapPlatformException('cacheTasks', error);
    }
  }

  @override
  Future<M3u8CacheInfo> sourceCacheInfo(M3u8Source source) async {
    try {
      final raw = await methodChannel.invokeMapMethod<Object?, Object?>(
        'sourceCacheInfo',
        _sourceArguments(source),
      );
      if (raw == null) {
        throw PlayerM3u8PlatformException(
          'invalid_cache_info',
          'Platform returned a null cache info payload.',
        );
      }
      return M3u8CacheInfo.fromMap(raw);
    } on PlatformException catch (error) {
      throw _mapPlatformException('sourceCacheInfo', error);
    }
  }

  @override
  Future<void> clearSourceCache(M3u8Source source) async {
    try {
      await methodChannel.invokeMethod<void>(
        'clearSourceCache',
        _sourceArguments(source),
      );
    } on PlatformException catch (error) {
      throw _mapPlatformException('clearSourceCache', error);
    }
  }

  @override
  Future<void> setDebugWatchdogEnabled({
    required bool enabled,
    Duration threshold = const Duration(milliseconds: 500),
  }) async {
    try {
      await methodChannel.invokeMethod<void>('setDebugWatchdogEnabled', {
        'enabled': enabled,
        'thresholdMs': threshold.inMilliseconds.clamp(100, 10000),
      });
    } on PlatformException catch (error) {
      throw _mapPlatformException('setDebugWatchdogEnabled', error);
    }
  }

  Future<void> _invokeVoid(String method, int playerId) async {
    try {
      await methodChannel.invokeMethod<void>(method, {'playerId': playerId});
    } on PlatformException catch (error) {
      throw _mapPlatformException(method, error);
    }
  }
}

PlayerM3u8PlatformException _mapPlatformException(
  String context,
  PlatformException error,
) {
  final mapped = PlayerM3u8PlatformException.fromPlatformException(error);
  debugLogPlayerError(
    context: 'platform:$context',
    error: M3u8PlayerError(
      code: mapped.code,
      message: mapped.message,
      details: mapped.details,
    ),
  );
  return mapped;
}

Map<String, Object?> _sourceArguments(M3u8Source source) {
  return <String, Object?>{
    'videoUrl': source.videoUrl,
    'audioUrl': source.audioUrl,
    'videoHeaders': source.videoHeaders,
    'audioHeaders': source.effectiveAudioHeaders,
    'sourceType': source.sourceType.platformValue,
    'cacheKey': source.cacheKey,
  };
}

void _debugAssertValidTaskId(String taskId) {
  if (taskId.trim().isEmpty) {
    throw ArgumentError.value(taskId, 'taskId', 'Task id must not be empty.');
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

void _debugAssertValidBrightness(double brightness) {
  if (brightness < 0 ||
      brightness > 1 ||
      brightness.isNaN ||
      brightness.isInfinite) {
    throw ArgumentError.value(
      brightness,
      'brightness',
      'Must be finite and between 0.0 and 1.0.',
    );
  }
}
