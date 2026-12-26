import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nodehost/features/monitoring/metric_chart.dart';
import 'package:nodehost/features/monitoring/monitoring_data.dart';
import 'package:nodehost/features/monitoring/monitoring_screen.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const control = MethodChannel('nodehost/control/v1');
  const events = MethodChannel('nodehost/events/v1');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  final commands = <MethodCall>[];
  var mode = 'DISABLED';

  setUp(() {
    mode = 'DISABLED';
    commands.clear();
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(control, (call) async {
      commands.add(call);
      switch (call.method) {
        case 'monitoring.start':
          mode = 'BALANCED';
          return null;
        case 'monitoring.snapshot':
          return {
            'mode': mode,
            'timestampMs': 1766720000000,
            'processes': [
              if (mode == 'BALANCED')
                {
                  'projectName': 'A project with a deliberately long name',
                  'projectId': 'fixture',
                  'state': 'RUNNING',
                  'processType': 'NODE_SERVER',
                  'processGeneration': 111,
                  'pid': 4221,
                  'metrics': {
                    'cpuPercent': {
                      'value': null,
                      'quality': 'UNAVAILABLE',
                      'unit': 'percent_one_core',
                      'reason': 'VALID_DELTA_REQUIRED',
                    },
                    'memoryRssBytes': {
                      'value': 10 * 1024 * 1024,
                      'quality': 'MEASURED',
                      'unit': 'bytes',
                    },
                  },
                },
            ],
          };
        case 'project.list':
        case 'monitoring.alerts.list':
        case 'monitoring.history':
          return [];
        default:
          return null;
      }
    });
  });

  tearDown(() {
    messenger.setMockMethodCallHandler(control, null);
    messenger.setMockMethodCallHandler(events, null);
  });

  testWidgets('activates monitoring and labels a missing CPU delta',
      (tester) async {
    tester.view.physicalSize = const Size(360, 820);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    final semantics = tester.ensureSemantics();
    await tester.pumpWidget(
      MaterialApp(
        theme: ThemeData(useMaterial3: true),
        builder: (context, child) => MediaQuery(
          data: MediaQuery.of(context)
              .copyWith(textScaler: TextScaler.linear(1.4)),
          child: child!,
        ),
        home: const MonitoringScreen(),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.text('Monitoring is disabled'), findsOneWidget);
    await tester.tap(find.text('Enable monitoring'));
    await tester.pumpAndSettle();
    expect(commands.any((call) => call.method == 'monitoring.start'), isTrue);
    expect(find.textContaining('Unavailable (one core)'), findsOneWidget);
    expect(find.textContaining('10.0 MiB'), findsOneWidget);
    expect(tester.takeException(), isNull);
    semantics.dispose();
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('history sends its bounded request and explicit export action',
      (tester) async {
    await tester.pumpWidget(const MaterialApp(home: MonitoringScreen()));
    await tester.pumpAndSettle();
    await tester.tap(find.text('History'));
    await tester.pumpAndSettle();
    final history =
        commands.lastWhere((call) => call.method == 'monitoring.history');
    expect(history.arguments['maximumPoints'], 300);
    expect(history.arguments['metric'], 'cpuPercent');
    expect(find.text('No measured points in this range.'), findsOneWidget);
    await tester.ensureVisible(find.text('Export CSV'));
    await tester.tap(find.text('Export CSV'));
    await tester.pumpAndSettle();
    final export =
        commands.lastWhere((call) => call.method == 'monitoring.export');
    expect(export.arguments['format'], 'CSV');
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('chart selection preserves quality and renders missing segments',
      (tester) async {
    await tester.pumpWidget(MaterialApp(
      theme: ThemeData.dark(),
      home: Scaffold(
          body: MetricChart(
        metric: 'memoryRssBytes',
        rows: [
          {
            'timestampMs': 1000,
            'value': 1048576,
            'unit': 'bytes',
            'quality': 'MEASURED',
            'validCount': 1,
            'missingCount': 0,
            'source': 'PROC_STATUS',
            'processGeneration': 1
          },
          {
            'timestampMs': 2000,
            'value': null,
            'unit': 'bytes',
            'quality': 'UNAVAILABLE',
            'validCount': 0,
            'missingCount': 1,
            'processGeneration': 1
          },
          {
            'timestampMs': 5000,
            'value': 2097152,
            'unit': 'bytes',
            'quality': 'MEASURED',
            'validCount': 1,
            'missingCount': 0,
            'source': 'PROC_STATUS',
            'processGeneration': 2
          },
        ],
      )),
    ));
    expect(find.textContaining('2.0 MiB'), findsOneWidget);
    await tester.tapAt(const Offset(10, 105));
    await tester.pump();
    expect(find.textContaining('1.0 MiB'), findsOneWidget);
    expect(metricValue(null, 'bytes'), 'Unavailable');
  });
}
