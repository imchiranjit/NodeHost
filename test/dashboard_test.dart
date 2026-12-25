import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nodehost/main.dart';
import 'package:nodehost/features/dashboard/dashboard.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const control = MethodChannel('nodehost/control/v1');
  const events = EventChannel('nodehost/events/v1');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  late List<Map<String, dynamic>> projects;
  late List<MethodCall> commands;

  setUp(() {
    projects = [
      {
        'id': 'one',
        'name': 'Catalogue API with a long project name',
        'port': 3000,
        'state': 'STOPPED'
      },
      {
        'id': 'two',
        'name': 'Upload worker',
        'port': 3001,
        'state': 'RUNNING',
        'health': {'status': 'HEALTHY'}
      },
    ];
    commands = [];
    messenger.setMockMethodCallHandler(
        const MethodChannel('nodehost/events/v1'), (_) async => null);
    messenger.setMockMethodCallHandler(control, (call) async {
      commands.add(call);
      return switch (call.method) {
        'project.list' => projects,
        'runtime.info' => {'available': true},
        'server.startAll' => {
            'jobId': 'job-1',
            'action': 'START',
            'finished': true,
            'results': {
              'one': {'status': 'SUCCEEDED'}
            },
            'completed': 1,
            'total': 1,
            'successful': ['one'],
            'skipped': [],
            'failed': {},
          },
        _ => null,
      };
    });
  });

  tearDown(() {
    messenger.setMockMethodCallHandler(control, null);
    messenger.setMockMethodCallHandler(
        const MethodChannel('nodehost/events/v1'), null);
  });

  testWidgets('search, select, and start only the selected project',
      (tester) async {
    await tester.pumpWidget(const NodeHostApp());
    await tester.pumpAndSettle();

    await tester.enterText(find.byType(TextField).first, 'Catalogue');
    await tester.pumpAndSettle();
    expect(find.text('Upload worker'), findsNothing);
    await tester.tap(find.byTooltip('Select projects'));
    await tester.pumpAndSettle();
    await tester.tap(find.byType(Checkbox).first);
    await tester.pumpAndSettle();
    await tester.tap(find.text('Start selected'));
    await tester.pumpAndSettle();

    expect(
        commands
            .singleWhere((call) => call.method == 'server.startAll')
            .arguments,
        {
          'ids': ['one']
        });
    expect(find.text('1 succeeded · 0 skipped · 0 failed'), findsOneWidget);
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('event gap and reconnect re-read the native snapshot',
      (tester) async {
    await tester.pumpWidget(const NodeHostApp());
    await tester.pumpAndSettle();
    projects[0] = {
      ...projects[0],
      'state': 'FAILED',
      'error': 'Restart budget exhausted'
    };
    for (final sequence in [5, 10]) {
      await messenger.handlePlatformMessage(
        events.name,
        events.codec.encodeSuccessEnvelope(
            {'version': 1, 'type': 'log.batch', 'sequence': sequence}),
        null,
      );
    }
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 150));
    await tester.pumpAndSettle();
    expect(find.textContaining('Restart budget exhausted'), findsOneWidget);

    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pumpAndSettle();
    projects[0] = {...projects[0], 'state': 'STOPPED', 'error': null};
    await tester.pumpWidget(const NodeHostApp());
    await tester.pumpAndSettle();
    expect(find.textContaining('Restart budget exhausted'), findsNothing);
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets(
      'compact and wide Material layouts support large text and touch labels',
      (tester) async {
    final semantics = tester.ensureSemantics();
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.view.resetPhysicalSize);
    for (final brightness in Brightness.values) {
      for (final size in [const Size(320, 700), const Size(1024, 900)]) {
        tester.view.physicalSize = size;
        await tester.pumpWidget(MaterialApp(
          theme: ThemeData(brightness: brightness, useMaterial3: true),
          home: const Dashboard(),
          builder: (context, child) => MediaQuery(
            data: MediaQuery.of(context)
                .copyWith(textScaler: TextScaler.linear(1.6)),
            child: child!,
          ),
        ));
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        await expectLater(tester, meetsGuideline(labeledTapTargetGuideline));
      }
    }
    await tester.pumpWidget(const SizedBox.shrink());
    semantics.dispose();
  });
}
