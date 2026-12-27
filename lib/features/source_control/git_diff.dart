import 'package:flutter/material.dart';

import '../../core/ui.dart';
import 'git_api.dart';

class GitDiffScreen extends StatefulWidget {
  const GitDiffScreen({
    super.key,
    required this.api,
    required this.title,
    required this.args,
    this.openFile,
    this.method = 'diff',
  });

  final GitApi api;
  final String title;
  final GitRow args;
  final String method;
  final void Function(String)? openFile;

  @override
  State<GitDiffScreen> createState() => _GitDiffScreenState();
}

class _GitDiffScreenState extends State<GitDiffScreen> {
  late Future<GitRow> request = widget.api.read(widget.method, widget.args);
  final scroll = ScrollController();
  List<_DiffLine> lines = [];
  final offsets = <String, int>{};
  final comparisonOffsets = <int, int>{};
  final comparison = <(_DiffLine?, _DiffLine?, _DiffLine?)>[];
  bool sideBySide = false;
  String? captured;
  static final hunk = RegExp(r'^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@');

  void parse(String text) {
    if (text == captured) return;
    captured = text;
    offsets.clear();
    comparisonOffsets.clear();
    comparison.clear();
    final raw = text.split('\n');
    var left = 0, right = 0;
    var inside = false;
    lines = List.generate(raw.length, (index) {
      final line = raw[index];
      if (line.startsWith('diff --git ')) {
        inside = false;
        offsets[line.substring(11)] = index;
      }
      final start = hunk.firstMatch(line);
      if (start != null) {
        left = int.parse(start.group(1)!);
        right = int.parse(start.group(2)!);
        inside = true;
      }
      if (inside && start == null) {
        if (line.startsWith('+')) return _DiffLine(line, null, right++, 1);
        if (line.startsWith('-')) return _DiffLine(line, left++, null, -1);
        if (line.startsWith(' ')) return _DiffLine(line, left++, right++, 0);
      }
      return _DiffLine(line, null, null, 0);
    });
  }

  void buildComparison() {
    if (comparison.isNotEmpty) return;
    for (var index = 0; index < lines.length;) {
      comparisonOffsets[index] = comparison.length;
      final line = lines[index];
      if (line.kind == 0) {
        comparison
            .add(line.old == null ? (null, null, line) : (line, line, null));
        index++;
        continue;
      }
      final removed = <_DiffLine>[];
      final added = <_DiffLine>[];
      while (index < lines.length && lines[index].kind != 0) {
        final changed = lines[index++];
        (changed.kind < 0 ? removed : added).add(changed);
      }
      final count =
          removed.length > added.length ? removed.length : added.length;
      for (var row = 0; row < count; row++) {
        comparison.add((
          row < removed.length ? removed[row] : null,
          row < added.length ? added[row] : null,
          null
        ));
      }
    }
  }

  Widget lineRow(BuildContext context, _DiffLine? line, double font,
      {bool? left}) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final kind = line?.kind ?? 0;
    final String content = line == null
        ? ''
        : left == null
            ? line.text
            : line.text.substring(1);
    final numbers = left == null
        ? [line?.old, line?.current]
        : [left ? line?.old : line?.current];
    return ColoredBox(
      color: switch (kind) {
        1 => colors.secondaryContainer,
        -1 => colors.errorContainer,
        _ => colors.surface,
      },
      child: Row(children: [
        for (final number in numbers)
          SizedBox(
              width: font * 3.2,
              child: Text(number?.toString() ?? '',
                  textAlign: TextAlign.center,
                  maxLines: 1,
                  style: theme.textTheme.labelSmall)),
        Expanded(
          child: SingleChildScrollView(
              scrollDirection: Axis.horizontal,
              child: Text(content,
                  maxLines: 1,
                  softWrap: false,
                  style: TextStyle(
                      fontFamily: 'monospace',
                      fontSize: 13,
                      color: switch (kind) {
                        1 => colors.onSecondaryContainer,
                        -1 => colors.onErrorContainer,
                        _ => colors.onSurface,
                      }))),
        ),
      ]),
    );
  }

  @override
  void dispose() {
    scroll.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final path = widget.args['path'] as String?;
    return Scaffold(
      appBar: AppBar(title: Text(widget.title), actions: [
        if (path != null && widget.openFile != null)
          IconButton(
              tooltip: 'Open file in editor',
              onPressed: () => widget.openFile!(path),
              icon: const Icon(Icons.edit_outlined)),
      ]),
      body: FutureBuilder<GitRow>(
        future: request,
        builder: (context, snapshot) {
          if (snapshot.hasError) {
            return PageList(children: [
              ErrorNotice(errorMessage(snapshot.error!),
                  retry: () => setState(() {
                        request = widget.api.read(widget.method, widget.args);
                      })),
            ]);
          }
          if (!snapshot.hasData) {
            return const Center(child: CircularProgressIndicator());
          }
          final data = snapshot.data!;
          final text = data['text'] as String? ?? '';
          if (text.isEmpty) return const Center(child: Text('No changes'));
          parse(text);
          return LayoutBuilder(builder: (context, constraints) {
            final wide = constraints.maxWidth >= 840;
            final compare = wide && sideBySide;
            if (compare) buildComparison();
            final font = MediaQuery.textScalerOf(context).scale(13);
            final lineHeight = font * 1.6 + 3;
            final pane = ListView.builder(
              controller: scroll,
              itemExtent: lineHeight,
              itemCount: compare ? comparison.length : lines.length,
              itemBuilder: (context, index) {
                if (!compare) return lineRow(context, lines[index], font);
                final (old, current, header) = comparison[index];
                if (header != null) return lineRow(context, header, font);
                return Row(children: [
                  Expanded(child: lineRow(context, old, font, left: true)),
                  const VerticalDivider(width: 1),
                  Expanded(child: lineRow(context, current, font, left: false)),
                ]);
              },
            );
            void go(int index) {
              if (scroll.hasClients) {
                final target = compare ? comparisonOffsets[index] ?? 0 : index;
                scroll.jumpTo((target * lineHeight)
                    .clamp(0.0, scroll.position.maxScrollExtent));
              }
            }

            return Column(children: [
              if (wide)
                Padding(
                  padding: const EdgeInsets.all(8),
                  child: SegmentedButton<bool>(
                    segments: const [
                      ButtonSegment(value: false, label: Text('Unified')),
                      ButtonSegment(value: true, label: Text('Side by side')),
                    ],
                    selected: {sideBySide},
                    onSelectionChanged: (value) =>
                        setState(() => sideBySide = value.single),
                  ),
                ),
              if (data['truncated'] == true)
                const Padding(
                    padding: EdgeInsets.all(12),
                    child: Text(
                        'Diff output reached its limit. Open one file to see its changes.')),
              if (constraints.maxWidth < 740 && offsets.length > 1)
                PopupMenuButton<int>(
                    onSelected: go,
                    itemBuilder: (context) => offsets.entries
                        .map((entry) => PopupMenuItem(
                            value: entry.value, child: Text(entry.key)))
                        .toList(),
                    child: const Padding(
                        padding: EdgeInsets.all(14),
                        child: Text('Jump to changed file'))),
              Expanded(
                  child: constraints.maxWidth >= 740 && offsets.length > 1
                      ? Row(children: [
                          SizedBox(
                              width: 240,
                              child: ListView.builder(
                                  itemCount: offsets.length,
                                  itemBuilder: (_, index) {
                                    final entry =
                                        offsets.entries.elementAt(index);
                                    return ListTile(
                                        title: Text(entry.key),
                                        onTap: () => go(entry.value));
                                  })),
                          const VerticalDivider(width: 1),
                          Expanded(child: pane),
                        ])
                      : pane),
            ]);
          });
        },
      ),
    );
  }
}

class _DiffLine {
  const _DiffLine(this.text, this.old, this.current, this.kind);
  final String text;
  final int? old, current;
  final int kind;
}

class GitTextScreen extends StatelessWidget {
  const GitTextScreen({super.key, required this.title, required this.text});
  final String title, text;

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: Text(title)),
        body: PageList(children: [
          SelectableText(text, style: const TextStyle(fontFamily: 'monospace')),
        ]),
      );
}
