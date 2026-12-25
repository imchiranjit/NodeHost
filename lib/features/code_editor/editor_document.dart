import 'dart:async';

import 'package:flutter/widgets.dart';
import 'package:re_editor/re_editor.dart';

import 'editor_syntax.dart';

class EditorDocument {
  EditorDocument(this.path, this.revision, String disk, String text,
      this.editable, int tabWidth)
      : baseline = disk,
        editing = controllerFor(text, tabWidth),
        syntax = EditorSyntax(path, text),
        bom = text.startsWith('\uFEFF'),
        lastBody = text {
    savedLines = editing.codeLines;
  }

  final String path;
  String revision, baseline, lastBody;
  bool editable, bom;
  final EditorSyntax syntax;
  CodeLineEditingController editing;
  CodeLines? savedLines;
  final scroll = CodeScrollController();
  final focus = FocusNode();
  Timer? draftTimer;
  int edits = 0;
  bool dirty = false,
      recovered = false,
      external = false,
      missing = false,
      saving = false;
  double vertical = 0, horizontal = 0;
  String? diagnostic;

  String get content => '${bom ? '\uFEFF' : ''}${editing.text}';
  String get name => path.split('/').last;

  static CodeLineEditingController controllerFor(String text, int tabWidth) {
    final first = text.indexOf(RegExp(r'[\r\n]'));
    final crlf = first >= 0 && text.startsWith('\r\n', first);
    return CodeLineEditingController.fromText(
      text.replaceFirst(RegExp(r'^\uFEFF'), ''),
      CodeLineOptions(
          lineBreak: crlf ? TextLineBreak.crlf : TextLineBreak.lf,
          indentSize: tabWidth),
    );
  }

  void go(int line, int column) {
    final index = line.clamp(0, editing.lineCount - 1);
    final offset = column.clamp(0, editing.codeLines[index].text.length);
    editing.selection =
        CodeLineSelection.collapsed(index: index, offset: offset);
    scroll.makeCenterIfInvisible(editing.selection.extent);
  }

  bool jumpToMatchingBracket() {
    final caret = editing.selection.extent;
    final lines = editing.text.split('\n');
    if (caret.index >= lines.length) return false;
    final local = lines[caret.index].replaceFirst(RegExp(r'\r$'), '');
    const pairs = {'(': ')', '[': ']', '{': '}', ')': '(', ']': '[', '}': '{'};
    final offset = [caret.offset, caret.offset - 1]
        .where((index) =>
            index >= 0 &&
            index < local.length &&
            pairs.containsKey(local[index]))
        .firstOrNull;
    if (offset == null) return false;
    final symbol = local[offset];
    final pair = pairs[symbol]!;
    final direction = '([{'.contains(symbol) ? 1 : -1;
    var line = caret.index;
    var column = offset + direction;
    var depth = 1;
    var remaining = 200000;
    while (line >= 0 && line < lines.length && remaining > 0) {
      final current = lines[line];
      while (column >= 0 && column < current.length && remaining-- > 0) {
        final value = current[column];
        if (value == symbol) depth++;
        if (value == pair && --depth == 0) {
          go(line, column);
          return true;
        }
        column += direction;
      }
      line += direction;
      if (line >= 0 && line < lines.length) {
        column = direction > 0 ? 0 : lines[line].length - 1;
      }
    }
    return false;
  }

  Map<String, dynamic> get session => {
        'path': path,
        'line': editing.selection.extentIndex,
        'column': editing.selection.extentOffset,
        'scroll': scroll.verticalScroller.hasClients
            ? scroll.verticalScroller.offset
            : vertical,
        'horizontal': scroll.horizontalScroller.hasClients
            ? scroll.horizontalScroller.offset
            : horizontal,
      };

  void rememberScroll() {
    if (scroll.verticalScroller.hasClients)
      vertical = scroll.verticalScroller.offset;
    if (scroll.horizontalScroller.hasClients)
      horizontal = scroll.horizontalScroller.offset;
  }

  void dispose() {
    draftTimer?.cancel();
    editing.dispose();
    scroll.dispose();
    scroll.verticalScroller.dispose();
    scroll.horizontalScroller.dispose();
    focus.dispose();
  }
}
