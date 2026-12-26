import 'dart:async';
import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:xterm/xterm.dart';

import '../../platform.dart';
import 'terminal_output.dart';

typedef TerminalRow = Map<String, dynamic>;

class TerminalApi {
  static const _eventChannel = EventChannel('nodehost/terminal/events/v1');
  static final events = _eventChannel.receiveBroadcastStream();

  static Future<dynamic> call(String name, [TerminalRow args = const {}]) =>
      NodeHost.call('terminal.$name', args);

  static Future<TerminalRow> settings() async =>
      NodeHost.map(await call('settings.get'));

  static Future<List<TerminalRow>> sessions() async =>
      NodeHost.maps(await call('list'));

  static bool active(TerminalRow row) => const {
        'CREATING',
        'STARTING',
        'RUNNING',
        'CLOSING'
      }.contains(row['state']);
}

class TerminalTab {
  TerminalTab(this.row, this.lines, this.changed, this.error) {
    _makeTerminal();
  }

  TerminalRow row;
  final int lines;
  final void Function() changed;
  final void Function(Object) error;
  late Terminal terminal;
  late TerminalOutput output;
  final selection = TerminalController();
  int offset = 0;
  bool disposed = false;
  bool lostOutput = false;
  bool reading = false;
  bool _clearing = false;
  bool initialized = false;
  bool streamEnded = false;
  bool ctrl = false;
  bool alt = false;
  bool shift = false;
  int attachmentEpoch = 0;
  Timer? _resizeTimer;
  (int, int)? _size;
  Future<void> _input = Future.value();
  int _pendingInput = 0;
  bool _sendingKey = false;
  bool _rendering = false;
  bool _replaying = true;

  String get id => row['sessionId'] as String;
  bool get running => row['state'] == 'RUNNING';
  TerminalRow get args => {
        'sessionId': id,
        'generation': row['generation'],
      };

  void _decode(String text) {
    _rendering = true;
    try {
      terminal.write(text);
    } finally {
      _rendering = false;
    }
  }

  void _makeTerminal() {
    terminal = Terminal(
      maxLines: lines,
      platform: TerminalTargetPlatform.android,
      onResize: (columns, rows, _, __) {
        _size = (columns.clamp(2, 500), rows.clamp(2, 500));
        requestResize();
      },
      onOutput: (text) {
        if (_rendering && _replaying) return;
        final armed = !_sendingKey && !_rendering && (ctrl || alt || shift);
        if (armed) {
          if (ctrl && text.length == 1) {
            final char = text.toLowerCase().codeUnitAt(0);
            if (char >= 97 && char <= 122)
              text = String.fromCharCode(char - 96);
          }
          if (shift && text.length == 1) text = text.toUpperCase();
          if (alt) text = '\x1b$text';
          clearModifiers();
        }
        send(text);
      },
    );
    terminal.resize(
        (row['columns'] as int?) ?? 80, (row['rows'] as int?) ?? 24);
    output = TerminalOutput(_decode);
  }

  Future<void> pull() async {
    if (reading || disposed || streamEnded || _clearing) return;
    reading = true;
    final epoch = attachmentEpoch;
    try {
      final data = NodeHost.map(
          await TerminalApi.call('getScrollback', {...args, 'offset': offset}));
      if (disposed || epoch != attachmentEpoch) return;
      final bytes = data['bytes'] as Uint8List;
      final start = data['offset'] as int;
      if (data['dropped'] == true) {
        output.close();
        selection.clearSelection();
        _makeTerminal();
        lostOutput = true;
        _replaying = true;
        changed();
      }
      final startIndex = data['dropped'] == true ? bytes.indexOf(10) + 1 : 0;
      output.add(
          startIndex == 0 ? bytes : Uint8List.sublistView(bytes, startIndex));
      offset = start + bytes.length;
      final more = offset < (data['end'] as int);
      if (!more) _replaying = false;
      if (!more && !initialized) {
        initialized = true;
        changed();
      }
      if (!more && !TerminalApi.active(row) && !streamEnded) {
        streamEnded = true;
        output.close();
      }
      // Yield a frame between 32 KiB batches so sustained output cannot starve input.
      if (more) Timer(const Duration(milliseconds: 16), pull);
    } catch (failure) {
      if (!disposed) error(failure);
    } finally {
      reading = false;
    }
  }

  void requestResize() {
    final size = _size;
    _resizeTimer?.cancel();
    if (size == null || disposed || !running) return;
    if (row['columns'] == size.$1 && row['rows'] == size.$2) return;
    _resizeTimer = Timer(const Duration(milliseconds: 100), () async {
      if (disposed || !running) return;
      try {
        final result = NodeHost.map(await TerminalApi.call(
            'resize', {...args, 'columns': size.$1, 'rows': size.$2}));
        if (disposed) return;
        row = result;
        changed();
      } catch (failure) {
        if (!disposed) error(failure);
      }
    });
  }

  void send(String text) {
    if (!running || disposed) return;
    final bytes = utf8.encode(text);
    if (bytes.isEmpty) return;
    if (_pendingInput + bytes.length > 64 * 1024) {
      error('Terminal input exceeds the 64 KiB queue.');
      return;
    }
    _pendingInput += bytes.length;
    _input = _input.then((_) async {
      try {
        for (var start = 0; start < bytes.length && !disposed; start += 4096) {
          await TerminalApi.call('write', {
            ...args,
            'bytes': Uint8List.fromList(
                bytes.sublist(start, (start + 4096).clamp(0, bytes.length))),
          });
        }
      } catch (failure) {
        if (!disposed) error(failure);
      } finally {
        _pendingInput -= bytes.length;
      }
    });
  }

  void sendKey(TerminalKey key) {
    _sendingKey = true;
    try {
      terminal.keyInput(key, ctrl: ctrl, alt: alt, shift: shift);
    } finally {
      _sendingKey = false;
      if (ctrl || alt || shift) clearModifiers();
    }
  }

  void clearModifiers() {
    ctrl = alt = shift = false;
    changed();
  }

  Future<void> clear() async {
    if (_clearing) return;
    _clearing = true;
    attachmentEpoch++;
    try {
      final end = await TerminalApi.call('clearScrollback', args) as int;
      if (disposed) return;
      offset = end;
      output.close();
      selection.clearSelection();
      terminal.write('\x1b[3J');
      output = TerminalOutput(_decode);
      lostOutput = false;
      streamEnded = false;
      changed();
    } finally {
      _clearing = false;
      unawaited(pull());
    }
  }

  void dispose() {
    disposed = true;
    _resizeTimer?.cancel();
    output.close();
    selection.dispose();
  }
}
