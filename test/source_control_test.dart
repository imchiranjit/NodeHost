import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nodehost/features/source_control/source_control_screen.dart';
import 'package:nodehost/features/source_control/git_diff.dart';
import 'package:nodehost/features/source_control/git_api.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const control = MethodChannel('nodehost/control/v1');
  const events = MethodChannel('nodehost/events/v1');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  const project = {'id': 'fixture', 'name': 'Fixture project'};

  setUp(() {
    messenger.setMockMethodCallHandler(events, (_) async => null);
  });
  tearDown(() {
    messenger.setMockMethodCallHandler(control, null);
    messenger.setMockMethodCallHandler(events, null);
  });

  testWidgets('selected working-tree status is rechecked before staging',
      (tester) async {
    final calls = <MethodCall>[];
    var staged = false;
    messenger.setMockMethodCallHandler(control, (call) async {
      calls.add(call);
      return switch (call.method) {
        'git.status' => {
            'initialized': true,
            'branch': 'main',
            'empty': false,
            'dirty': true,
            'token': staged ? 'after' : 'before',
            'changes': [
              {
                'path': 'server.js',
                'index': staged ? 'M' : '.',
                'worktree': staged ? '.' : 'M',
                'kind': 'tracked',
              },
            ],
          },
        'git.stage' => {'jobId': 'git-stage-fixture'},
        'git.jobs.status' => () {
            staged = true;
            return {
              'jobId': 'git-stage-fixture',
              'state': 'COMPLETED',
              'completedAt': 1
            };
          }(),
        _ => null,
      };
    });
    await tester.pumpWidget(
      const MaterialApp(home: SourceControlScreen(project: project)),
    );
    await tester.pumpAndSettle();
    expect(find.text('main'), findsOneWidget);
    expect(find.text('Index . · Worktree M'), findsOneWidget);
    await tester.tap(find.byType(Checkbox));
    await tester.pump();
    await tester.tap(find.text('Stage selected'));
    await tester.pumpAndSettle();
    final request = calls.singleWhere((call) => call.method == 'git.stage');
    expect(request.arguments['projectId'], 'fixture');
    expect(request.arguments['token'], 'before');
    expect(request.arguments['paths'], ['server.js']);
    await tester.tap(find.text('Staged').first);
    await tester.pump();
    expect(find.text('Index M · Worktree .'), findsOneWidget);
  });

  testWidgets(
      'repository initialization stays explicit on compact and wide screens',
      (tester) async {
    final calls = <MethodCall>[];
    messenger.setMockMethodCallHandler(control, (call) async {
      calls.add(call);
      return {'initialized': false};
    });

    for (final size in [const Size(360, 780), const Size(1000, 780)]) {
      await tester.binding.setSurfaceSize(size);
      await tester.pumpWidget(MaterialApp(
        theme: ThemeData.dark(),
        home: const MediaQuery(
          data: MediaQueryData(textScaler: TextScaler.linear(1.8)),
          child: SourceControlScreen(project: project),
        ),
      ));
      await tester.pumpAndSettle();
      expect(find.text('Initialize Git'), findsOneWidget);
      expect(tester.takeException(), isNull);
    }
    await tester.tap(find.text('Initialize Git'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    expect(calls.where((call) => call.method == 'git.init'), isEmpty);
    await tester.binding.setSurfaceSize(null);
  });

  testWidgets(
      'wide diff pairs removals and additions without losing either side',
      (tester) async {
    await tester.binding.setSurfaceSize(const Size(900, 660));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    messenger.setMockMethodCallHandler(
        control,
        (_) async => {
              'text':
                  '@@ -10,2 +10,2 @@\n stable\n-previous value\n+updated value\n',
            });
    await tester.pumpWidget(const MaterialApp(
        home: GitDiffScreen(
      api: GitApi('fixture'),
      title: 'Diff',
      args: {'mode': 'staged'},
    )));
    await tester.pumpAndSettle();
    expect(find.text('-previous value'), findsOneWidget);
    await tester.tap(find.text('Side by side'));
    await tester.pump();
    expect(find.text('previous value'), findsOneWidget);
    expect(find.text('updated value'), findsOneWidget);
    expect(find.text('stable'), findsNWidgets(2));
  });
}
