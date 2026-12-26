import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nodehost/features/package_manager/package_manager_screen.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const control = MethodChannel('nodehost/control/v1');
  const events = MethodChannel('nodehost/events/v1');
  const project = {
    'id': 'fixture',
    'name': 'Package fixture',
    'state': 'RUNNING'
  };
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  late List<MethodCall> calls;

  setUp(() {
    calls = [];
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(control, (call) async {
      calls.add(call);
      switch (call.method) {
        case 'project.list':
          return [project];
        case 'packages.audit.status':
          return {'status': 'NOT_PERFORMED'};
        case 'packages.job.active':
          return [];
        case 'packages.listInstalled':
          return {
            'items': [],
            'directCount': 0,
            'installedCount': 0,
            'missingCount': 0
          };
        case 'packages.recent':
          return {
            'searches': ['express'],
            'viewed': []
          };
        case 'packages.search.cancel':
          return true;
        case 'packages.search':
          return {
            'items': [
              {
                'name': '@types/node',
                'version': '24.0.0',
                'description': 'TypeScript definitions for Node.js'
              },
            ],
            'nextOffset': null,
          };
        case 'packages.registry.list':
          return {'trustedScripts': false};
        case 'packages.metadata':
        case 'packages.compatibility':
          return {
            'name': '@types/node',
            'latest': '24.0.0',
            'version': '24.0.0',
            'versions': ['24.0.0', '23.1.1-alpha.1'],
            'warnings': ['METADATA_COMPATIBLE']
          };
        case 'packages.install':
        case 'packages.historyDetails':
          return {
            'jobId': 'job',
            'operation': 'INSTALL',
            'state': 'COMPLETED',
            'logs': 'added a package'
          };
        default:
          return null;
      }
    });
  });

  tearDown(() {
    messenger.setMockMethodCallHandler(control, null);
    messenger.setMockMethodCallHandler(events, null);
  });

  testWidgets('debounces discovery and requires stop consent before install',
      (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(400, 840);
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.view.resetPhysicalSize);

    await tester.pumpWidget(
        const MaterialApp(home: PackageManagerScreen(project: project)));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Discover packages'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextFormField), '@types/no');
    await tester.pump(const Duration(milliseconds: 120));
    await tester.enterText(find.byType(TextFormField), '@types/node');
    await tester.pump(const Duration(milliseconds: 360));
    await tester.pumpAndSettle();
    expect(
        calls.where((call) => call.method == 'packages.search'), hasLength(1));
    expect(
        calls
            .singleWhere((call) => call.method == 'packages.search')
            .arguments['query'],
        '@types/node');
    await tester.tap(find.widgetWithText(ListTile, '@types/node'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Install package'));
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('Choose a published version'));
    await tester.pumpAndSettle();
    expect(find.text('Prerelease'), findsOneWidget);
    await tester.tap(find.text('24.0.0'));
    await tester.pumpAndSettle();
    expect(
        tester
            .widget<FilledButton>(
                find.widgetWithText(FilledButton, 'Review version'))
            .onPressed,
        isNull);
    await tester.ensureVisible(find.text('Stop the server and its tunnel'));
    await tester.tap(find.text('Stop the server and its tunnel'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Review version'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Stop and continue'));
    await tester.pumpAndSettle();
    final args = calls
        .singleWhere((call) => call.method == 'packages.install')
        .arguments as Map;
    expect(args['stopRunningServer'], true);
    expect(args['restartAfterInstall'], false);
    expect(args['allowLifecycleScripts'], false);
    expect((args['packages'] as List).single['version'], '24.0.0');
    expect(find.text('Completed'), findsOneWidget);
    expect(find.text('added a package'), findsOneWidget);
  });

  testWidgets('package dashboard fits a compact dark viewport with large text',
      (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(360, 740);
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.view.resetPhysicalSize);
    await tester.pumpWidget(MaterialApp(
        theme: ThemeData.dark(),
        builder: (context, child) => MediaQuery(
            data: MediaQuery.of(context)
                .copyWith(textScaler: const TextScaler.linear(1.65)),
            child: child!),
        home: const PackageManagerScreen(project: project)));
    await tester.pumpAndSettle();
    expect(find.text('Package manager'), findsOneWidget);
    expect(find.text('Discover packages'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });
}
