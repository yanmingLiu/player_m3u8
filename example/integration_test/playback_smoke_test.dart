import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:integration_test/integration_test.dart';
import 'package:player_m3u8/player_m3u8.dart';
import 'package:player_m3u8/player_m3u8_platform_interface.dart';

Future<void> _waitUntil(
  WidgetTester tester,
  bool Function() predicate, {
  Duration timeout = const Duration(seconds: 25),
  required String reason,
  M3u8PlayerController? controller,
}) async {
  final deadline = DateTime.now().add(timeout);
  while (DateTime.now().isBefore(deadline)) {
    await tester.pump(const Duration(milliseconds: 200));
    if (predicate()) {
      return;
    }
    await Future<void>.delayed(const Duration(milliseconds: 200));
  }
  final value = controller?.value;
  fail(
    'Timed out waiting for: $reason '
    '(isInitialized=${value?.isInitialized}, '
    'hasFirstFrame=${value?.hasFirstFrame}, '
    'isPlaying=${value?.isPlaying}, '
    'isBuffering=${value?.isBuffering}, '
    'position=${value?.position}, '
    'error=${value?.error})',
  );
}

void main() {
  IntegrationTestWidgetsFlutterBinding.ensureInitialized();

  testWidgets(
    'real device smoke: cache info, HLS firstFrame, seek, concurrent setSource, MP4 and error category',
    (WidgetTester tester) async {
      await PlayerM3u8Platform.instance.setDebugWatchdogEnabled(
        enabled: true,
        threshold: const Duration(milliseconds: 500),
      );
      addTearDown(() async {
        await PlayerM3u8Platform.instance.setDebugWatchdogEnabled(
          enabled: false,
        );
      });

      final cacheInfo = await M3u8PlayerCache.info();
      expect(cacheInfo.maxSizeBytes, greaterThan(0));

      final controller = M3u8PlayerController();
      var disposed = false;
      addTearDown(() {
        if (!disposed) {
          controller.dispose();
        }
      });

      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: Center(
              child: SizedBox(
                width: 320,
                height: 180,
                child: M3u8Player(controller: controller),
              ),
            ),
          ),
        ),
      );

      // 1. HLS initial playback and firstFrame verification.
      await controller.initialize(
        source: const M3u8Source(
          videoUrl: 'https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8',
        ),
        autoPlay: true,
      );
      await _waitUntil(
        tester,
        () =>
            controller.value.isInitialized &&
            controller.value.hasFirstFrame &&
            controller.value.isPlaying &&
            controller.value.position > Duration.zero,
        reason: 'HLS initialized, hasFirstFrame, isPlaying and advancing position',
        controller: controller,
      );
      expect(controller.value.size.width, greaterThan(0));
      expect(controller.value.hasFirstFrame, isTrue);
      expect(controller.sourceGeneration, 1);

      // 2. Pause / seek / resume verification.
      await controller.pause();
      await _waitUntil(
        tester,
        () => !controller.value.isPlaying,
        timeout: const Duration(seconds: 8),
        reason: 'HLS paused',
        controller: controller,
      );
      await controller.seekTo(const Duration(seconds: 15));
      await _waitUntil(
        tester,
        () => controller.value.position >= const Duration(seconds: 10),
        timeout: const Duration(seconds: 10),
        reason: 'HLS seek to >= 10s',
        controller: controller,
      );
      await controller.play();
      await _waitUntil(
        tester,
        () => controller.value.isPlaying,
        timeout: const Duration(seconds: 8),
        reason: 'HLS resumed playing',
        controller: controller,
      );

      // 3. Concurrent setSource to progressive MP4 without StateError.
      final firstSwitch = controller.setSource(
        const M3u8Source(
          videoUrl: 'https://media.w3.org/2010/05/sintel/trailer.mp4',
          sourceType: M3u8SourceType.progressive,
        ),
        autoPlay: true,
      );
      await controller.setSource(
        const M3u8Source(
          videoUrl: 'https://vjs.zencdn.net/v/oceans.mp4',
          sourceType: M3u8SourceType.progressive,
        ),
        autoPlay: true,
      );
      await firstSwitch;

      await _waitUntil(
        tester,
        () =>
            controller.value.isInitialized &&
            controller.value.hasFirstFrame &&
            controller.value.isPlaying,
        reason: 'Progressive MP4 initialized, hasFirstFrame and isPlaying',
        controller: controller,
      );
      expect(controller.value.hasFirstFrame, isTrue);
      expect(controller.value.error, isNull);

      // 4. Switch back to HLS to verify serial release & re-init.
      await controller.setSource(
        const M3u8Source(
          videoUrl: 'https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8',
        ),
        autoPlay: true,
      );
      await _waitUntil(
        tester,
        () =>
            controller.value.isInitialized &&
            controller.value.hasFirstFrame &&
            controller.value.isPlaying,
        reason: 'Second HLS initialized, hasFirstFrame and isPlaying',
        controller: controller,
      );

      // 5. Unified error category verification (404 should map to source without internal recovery).
      await controller.setSource(
        const M3u8Source(
          videoUrl: 'https://test-streams.mux.dev/nonexistent_smoke_404.m3u8',
        ),
        autoPlay: true,
      );
      await _waitUntil(
        tester,
        () => controller.value.hasError,
        timeout: const Duration(seconds: 20),
        reason: '404 error reported',
        controller: controller,
      );
      expect(controller.value.error, isNotNull);
      expect(controller.value.error!.category, isNot(M3u8ErrorCategory.unknown));
      expect(controller.value.error!.recoveryAttempted, isFalse);

      // Dispose explicitly and allow native release logs to flush.
      controller.dispose();
      disposed = true;
      await Future<void>.delayed(const Duration(milliseconds: 500));
    },
  );
}
