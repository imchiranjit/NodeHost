import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:re_editor/re_editor.dart';

import 'package:nodehost/features/project_files/file_explorer.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('nodehost/control/v1');
  const eventChannel = MethodChannel('nodehost/events/v1');
  const project = {'id': 'fixture', 'name': 'File fixture', 'state': 'STOPPED'};
  const revision =
      'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa';
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  late List<MethodCall> calls;
  late Map<String, Map<String, dynamic>> draft;

  Map<String, dynamic> entry(String path, String type) => {
        'relativePath': path,
        'type': type,
        'name': path.split('/').last,
        'editable': type == 'file',
        'size': 16,
        'modifiedAt': '2026-12-25T12:00:00Z',
      };

  setUp(() {
    calls = [];
    draft = {};
    messenger.setMockMethodCallHandler(eventChannel, (_) async => null);
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      final args = Map<String, dynamic>.from(call.arguments as Map);
      final path = args['relativePath'] as String? ?? '';
      switch (call.method) {
        case 'files.list':
          final query = args['query'] as String;
          final rows = path.isEmpty
              ? [entry('src', 'directory'), entry('README.md', 'file')]
              : [
                  entry('src/server.js', 'file'),
                  entry('src/config.json', 'file')
                ];
          return {
            'entries': rows
                .where((item) => (item['name'] as String).contains(query))
                .toList(),
            'hasMore': false
          };
        case 'files.settings':
          return {'restartMode': 'DISABLED'};
        case 'editor.session.load':
          return {};
        case 'editor.draft.read':
          return draft[path];
        case 'editor.draft.write':
          draft[path] = {
            'content': args['content'],
            'revision': args['expectedRevision']
          };
          return null;
        case 'editor.draft.delete':
          draft.remove(path);
          return null;
        case 'files.readText':
          return {
            'content': 'const port = 3000;\n',
            'revision': revision,
            'editable': true
          };
        case 'files.revision':
          return revision;
        case 'files.writeText':
          return {'revision': revision, 'changed': true};
        case 'project.list':
          return [project];
        default:
          return null;
      }
    });
  });

  tearDown(() {
    messenger.setMockMethodCallHandler(channel, null);
    messenger.setMockMethodCallHandler(eventChannel, null);
  });

  testWidgets('navigates, filters, selects and creates relative paths',
      (tester) async {
    await tester
        .pumpWidget(const MaterialApp(home: FileExplorer(project: project)));
    await tester.pumpAndSettle();
    await tester.tap(find.text('src'));
    await tester.pumpAndSettle();
    expect(find.text('server.js'), findsOneWidget);
    await tester.tap(find.byTooltip('Filter filenames'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), 'config');
    await tester.pump(const Duration(milliseconds: 300));
    await tester.pumpAndSettle();
    expect(find.text('server.js'), findsNothing);
    await tester.tap(find.byTooltip('Actions for config.json'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Select'));
    await tester.pumpAndSettle();
    expect(find.text('1 selected'), findsOneWidget);
    await tester.tap(find.byTooltip('Clear selection'));
    await tester.tap(find.text('New file'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextFormField), 'notes.txt');
    await tester.tap(find.text('Create'));
    await tester.pumpAndSettle();
    final request = calls.lastWhere((call) => call.method == 'files.create');
    expect(request.arguments['relativePath'], 'src/notes.txt');
    expect(request.arguments['projectId'], 'fixture');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('editor recovers a draft and commits with its original revision',
      (tester) async {
    draft['src/server.js'] = {
      'content': 'const port = 4567;\n',
      'revision': revision
    };
    await tester
        .pumpWidget(const MaterialApp(home: FileExplorer(project: project)));
    await tester.pumpAndSettle();
    await tester.tap(find.text('src'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('server.js'));
    await tester.pumpAndSettle();
    expect(find.text('Recovered unsaved draft'), findsOneWidget);
    final editor = tester.widget<CodeEditor>(find.byType(CodeEditor));
    expect(editor.controller!.text, 'const port = 4567;\n');
    editor.controller!.replaceSelection(
        '// edit\n', const CodeLineSelection.collapsed(index: 0, offset: 0));
    await tester.pump(const Duration(milliseconds: 600));
    await tester.pumpAndSettle();
    expect(draft['src/server.js']!['content'], '// edit\nconst port = 4567;\n');
    await tester.tap(find.byTooltip('Save'));
    await tester.pumpAndSettle();
    final request = calls.lastWhere((call) => call.method == 'files.writeText');
    expect(request.arguments['expectedRevision'], revision);
    expect(request.arguments['content'], '// edit\nconst port = 4567;\n');
    expect(draft, isEmpty);
    await tester.pumpWidget(const SizedBox.shrink());
  });
}
