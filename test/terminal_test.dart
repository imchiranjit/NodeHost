import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nodehost/features/terminal/terminal_output.dart';
import 'package:nodehost/features/terminal/terminal_screen.dart';
import 'package:xterm/xterm.dart';

void main() {
  test('PTY output streams UTF-8 across arbitrary boundaries', () {
    final text = StringBuffer();
    final decoder = TerminalOutput(text.write);
    final bytes = utf8.encode('résumé • 終 🐈\r\n');
    for (final byte in bytes) {
      decoder.add([byte]);
    }
    decoder.close();
    expect(text.toString(), 'résumé • 終 🐈\r\n');
  });

  test('OSC and malformed or oversized controls are contained', () {
    final text = StringBuffer();
    final decoder = TerminalOutput(text.write);
    decoder.add(utf8.encode('safe\x1b]52;c;abc'));
    decoder.add(utf8.encode('\x1b\\\x1b]8;;https://example.com\x07link'));
    decoder.add(utf8.encode('\x1b[38;2m\x1b[${'0' * 300}m\x1b[9999b!'));
    decoder.close();
    expect(text.toString(), 'safelink!');
  });

  test('color and alternate screen retain independent buffers', () {
    final terminal = Terminal();
    final decoder = TerminalOutput(terminal.write);
    decoder.add(utf8.encode('\x1b[31mNORMAL\x1b[0m'));
    expect(terminal.buffer.getText(), contains('NORMAL'));
    decoder.add(utf8.encode('\x1b[?1049hALT'));
    expect(terminal.isUsingAltBuffer, isTrue);
    expect(terminal.buffer.getText(), contains('ALT'));
    expect(terminal.buffer.getText(), isNot(contains('NORMAL')));
    decoder.add(utf8.encode('\x1b[?1049l'));
    expect(terminal.buffer.getText(), contains('NORMAL'));
  });

  testWidgets('tabs route control bytes to only the selected live session',
      (tester) async {
    const channel = MethodChannel('nodehost/control/v1');
    const events = MethodChannel('nodehost/terminal/events/v1');
    final writes = <Map<dynamic, dynamic>>[];
    final rows = [
      for (final title in ['First', 'Second'])
        {
          'sessionId': title,
          'generation': 1,
          'title': title,
          'state': 'RUNNING',
          'columns': 80,
          'rows': 24,
        },
    ];
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(channel, (call) async {
      final args = call.arguments as Map<dynamic, dynamic>;
      return switch (call.method) {
        'terminal.settings.get' => {
            'lastSessionId': 'First',
            'restoreLast': true
          },
        'terminal.list' => rows,
        'project.list' => [],
        'terminal.attach' ||
        'terminal.resize' =>
          rows.singleWhere((row) => row['sessionId'] == args['sessionId']),
        'terminal.getScrollback' => {
            'offset': 0,
            'end': 0,
            'dropped': false,
            'bytes': Uint8List(0)
          },
        'terminal.write' => writes.add(args),
        _ => null,
      };
    });
    await tester.pumpWidget(const MaterialApp(home: TerminalScreen()));
    await tester.pump(const Duration(milliseconds: 140));
    await tester.pump();
    expect(find.byType(TerminalView), findsOneWidget);
    final first =
        tester.widget<TerminalView>(find.byType(TerminalView)).terminal;
    first.write('retained screen output');
    await tester.tap(find.text('Second'));
    await tester.pump(const Duration(milliseconds: 100));
    final terminal = tester.widget<TerminalView>(find.byType(TerminalView));
    terminal.terminal.keyInput(TerminalKey.keyC, ctrl: true);
    await tester.pump();
    expect(writes.single['sessionId'], 'Second');
    expect(writes.single['bytes'], [3]);
    await tester.tap(find.text('First'));
    await tester.pump();
    final restored =
        tester.widget<TerminalView>(find.byType(TerminalView)).terminal;
    expect(restored, same(first));
    expect(restored.buffer.getText(), contains('retained screen output'));
    await tester.pumpWidget(const SizedBox());
    await tester.pumpAndSettle();
  });
}
