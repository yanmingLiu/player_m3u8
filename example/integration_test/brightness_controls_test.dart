import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:integration_test/integration_test.dart';
import 'package:player_m3u8/player_m3u8.dart';

void main() {
  IntegrationTestWidgetsFlutterBinding.ensureInitialized();

  testWidgets('brightness survives showing and hiding playback controls', (
    tester,
  ) async {
    final original = await M3u8ScreenBrightness.get();
    addTearDown(() => M3u8ScreenBrightness.set(original));
    await M3u8ScreenBrightness.set(0.35);
    final controller = M3u8PlayerController();
    addTearDown(controller.dispose);
    var visible = false;
    await tester.pumpWidget(
      MaterialApp(
        home: StatefulBuilder(
          builder: (context, setState) {
            return M3u8PlayerGestureControls(
              controller: controller,
              onTap: () => setState(() => visible = !visible),
              child: Center(child: Text(visible ? 'controls' : 'video')),
            );
          },
        ),
      ),
    );
    final area = tester.getRect(find.byType(M3u8PlayerGestureControls));
    final start = area.topLeft + Offset(area.width * 0.2, area.height * 0.7);
    final gesture = await tester.startGesture(start);
    await tester.pump(const Duration(milliseconds: 100));
    await gesture.moveBy(Offset(0, -area.height * 0.22));
    await gesture.up();
    await tester.pump(const Duration(milliseconds: 800));
    Color dimming() => tester
        .widgetList<ColoredBox>(find.byType(ColoredBox))
        .singleWhere((box) => box.color.a < 1)
        .color;
    final adjusted = dimming();
    expect(adjusted.a, closeTo(0.2795, 0.005));
    for (final label in ['controls', 'video']) {
      await tester.tapAt(start);
      await tester.pump(const Duration(milliseconds: 800));
      expect(find.text(label), findsOneWidget);
      expect(dimming(), adjusted);
    }
    final next = await tester.startGesture(start);
    await tester.pump(const Duration(milliseconds: 100));
    await next.moveBy(Offset(0, -area.height * 0.05));
    await next.up();
    await tester.pump(const Duration(milliseconds: 800));
    expect(dimming().a, lessThan(adjusted.a));
  });
}
