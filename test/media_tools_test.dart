import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nodehost/features/media_tools/media_tools_screen.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('nodehost/control/v1');
  const events = MethodChannel('nodehost/events/v1');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  final calls = <MethodCall>[];

  setUp(() {
    calls.clear();
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return switch (call.method) {
        'media.runtimeInfo' => {'available': true, 'integrity': 'VERIFIED'},
        'media.inputs.list' => [
            {'id': 'synthetic-file', 'name': 'Long synthetic fixture 測試.mp4'},
          ],
        'media.outputs.list' => [
            {
              'jobId': 'synthetic-hls',
              'operation': 'streaming.generate',
              'state': 'COMPLETED',
              'endedAt': 1,
              'output': 'DIRECTORY',
              'formats': ['HLS'],
            },
          ],
        'media.jobs.list' || 'project.list' => [],
        'media.probe' => {'jobId': 'queued-inspection', 'state': 'QUEUED'},
        _ => <String, dynamic>{},
      };
    });
  });

  tearDown(() {
    messenger.setMockMethodCallHandler(channel, null);
    messenger.setMockMethodCallHandler(events, null);
  });

  testWidgets('submits inspection for the selected input on a compact screen',
      (tester) async {
    tester.view.physicalSize = const Size(390, 820);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await tester.pumpWidget(const MaterialApp(home: MediaToolsScreen()));
    await tester.pumpAndSettle();
    expect(find.text('Long synthetic fixture 測試.mp4'), findsOneWidget);
    final inspect = find.widgetWithText(FilledButton, 'Inspect media');
    await tester.ensureVisible(inspect);
    await tester.tap(inspect);
    await tester.pumpAndSettle();
    final call = calls.singleWhere((call) => call.method == 'media.probe');
    expect(call.arguments, {'inputId': 'synthetic-file'});
    expect(find.text('Completed outputs'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets(
      'completed HLS output offers HLS actions in an enlarged dark layout',
      (tester) async {
    tester.view.physicalSize = const Size(950, 800);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await tester.pumpWidget(MaterialApp(
      theme: ThemeData.dark(),
      builder: (context, child) => MediaQuery(
        data: MediaQuery.of(context)
            .copyWith(textScaler: const TextScaler.linear(1.4)),
        child: child!,
      ),
      home: const MediaToolsScreen(),
    ));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Jobs and outputs'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Generate adaptive streaming'));
    await tester.pumpAndSettle();
    expect(find.text('Inspect HLS'), findsOneWidget);
    expect(find.text('Serve HLS'), findsOneWidget);
    expect(find.text('Inspect DASH'), findsNothing);
    expect(tester.takeException(), isNull);
  });
}
