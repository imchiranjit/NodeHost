import 'package:flutter/material.dart';

import '../../core/ui.dart';
import 'file_dialogs.dart';
import 'files_api.dart';

class RecoveryScreen extends StatefulWidget {
  const RecoveryScreen({super.key, required this.api, this.path, this.current});
  final ProjectFilesApi api;
  final String? path, current;

  @override
  State<RecoveryScreen> createState() => _RecoveryScreenState();
}

class _RecoveryScreenState extends State<RecoveryScreen> {
  late final prefix = widget.path == null ? 'files.trash' : 'files.versions';
  late Future<List<Map<String, dynamic>>> records = load();
  String? error;
  bool busy = false;

  Future<List<Map<String, dynamic>>> load() => widget.api.rows(
      '$prefix.list', {if (widget.path != null) 'relativePath': widget.path});

  Future<void> action(String method, Map<String, dynamic> row) async {
    if (busy) return;
    final args = {'recordId': row['id']};
    if (method == 'delete') {
      if (!await confirmAction(context, 'Permanently delete?',
          'This recovery copy will be removed.', 'Delete permanently')) return;
      args['confirmed'] = true;
    }
    if (method == 'restore') {
      final choice = await conflictChoice(context);
      if (choice == null) return;
      args['conflict'] = choice;
    }
    if (!mounted) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      await widget.api.call('$prefix.$method', args);
      if (mounted) setState(() => records = load());
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> compare(Map<String, dynamic> row) async {
    try {
      final previous = await widget.api
          .call('$prefix.read', {'recordId': row['id']}) as String;
      if (!mounted) return;
      await Navigator.push(
          context,
          MaterialPageRoute(
              builder: (_) => FileDiffScreen(
                    path: row['relativePath'] as String,
                    previous: previous,
                    current: widget.current ?? '',
                    previousLabel: 'Saved version',
                    currentLabel: 'Editor',
                  )));
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(
            title:
                Text(widget.path == null ? 'Project trash' : 'File history')),
        body: Column(
          children: [
            if (busy)
              const LinearProgressIndicator(semanticsLabel: 'Recovering file'),
            if (error != null)
              Padding(
                  padding: const EdgeInsets.all(12),
                  child: ErrorNotice(error!)),
            Expanded(
              child: FutureBuilder(
                future: records,
                builder: (context, snapshot) {
                  if (snapshot.hasError)
                    return ErrorNotice(errorMessage(snapshot.error!),
                        retry: () => setState(() => records = load()));
                  final data = snapshot.data;
                  if (data == null)
                    return const Center(child: CircularProgressIndicator());
                  if (data.isEmpty)
                    return const Center(child: Text('No recovery copies'));
                  return ListView.builder(
                    itemCount: data.length,
                    itemBuilder: (_, index) {
                      final row = data[index];
                      final date = DateTime.fromMillisecondsSinceEpoch(
                          row['timestamp'] as int);
                      return ListTile(
                        title: Text('${row['relativePath']}'),
                        subtitle: Text(
                            '${date.toLocal()} · ${row['size']} B · ${row['origin']}'),
                        onTap: widget.path == null ? null : () => compare(row),
                        trailing: PopupMenuButton<String>(
                          tooltip: 'Recovery actions',
                          enabled: !busy,
                          onSelected: (method) => action(method, row),
                          itemBuilder: (_) => const [
                            PopupMenuItem(
                                value: 'restore', child: Text('Restore')),
                            PopupMenuItem(
                                value: 'delete',
                                child: Text('Delete permanently')),
                          ],
                        ),
                      );
                    },
                  );
                },
              ),
            ),
          ],
        ),
      );
}

class FileDiffScreen extends StatelessWidget {
  const FileDiffScreen({
    super.key,
    required this.path,
    required this.previous,
    required this.current,
    required this.previousLabel,
    required this.currentLabel,
  });
  final String path, previous, current, previousLabel, currentLabel;

  @override
  Widget build(BuildContext context) {
    final left = previous.split('\n'), right = current.split('\n');
    var prefix = 0;
    while (prefix < left.length &&
        prefix < right.length &&
        left[prefix] == right[prefix]) {
      prefix++;
    }
    var suffix = 0;
    while (suffix < left.length - prefix &&
        suffix < right.length - prefix &&
        left[left.length - suffix - 1] == right[right.length - suffix - 1]) {
      suffix++;
    }
    return Scaffold(
      appBar: AppBar(title: Text(path.split('/').last)),
      body: LayoutBuilder(
        builder: (context, constraints) {
          final panels = [
            diffPanel(context, previousLabel, left, prefix, suffix, false),
            diffPanel(context, currentLabel, right, prefix, suffix, true),
          ];
          return constraints.maxWidth >= 720
              ? Row(
                  children:
                      panels.map((panel) => Expanded(child: panel)).toList())
              : Column(
                  children:
                      panels.map((panel) => Expanded(child: panel)).toList());
        },
      ),
    );
  }

  Widget diffPanel(BuildContext context, String label, List<String> lines,
      int prefix, int suffix, bool addition) {
    final scheme = Theme.of(context).colorScheme;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        ListTile(
            dense: true,
            title: Text(label),
            subtitle: Text(prefix == lines.length
                ? 'No changed lines'
                : '${prefix + 1}–${lines.length - suffix}')),
        const Divider(height: 1),
        Expanded(
          child: SelectionArea(
            child: ListView.builder(
              itemCount: lines.length,
              itemBuilder: (context, index) {
                final changed =
                    index >= prefix && index < lines.length - suffix;
                return Container(
                  color: changed
                      ? (addition
                          ? scheme.primaryContainer
                          : scheme.errorContainer)
                      : null,
                  padding:
                      const EdgeInsets.symmetric(horizontal: 12, vertical: 3),
                  child: Text(
                      '${changed ? (addition ? '+' : '−') : ' '} ${index + 1}  ${lines[index]}',
                      style: TextStyle(
                          fontFamily: 'monospace',
                          color: changed
                              ? (addition
                                  ? scheme.onPrimaryContainer
                                  : scheme.onErrorContainer)
                              : scheme.onSurface)),
                );
              },
            ),
          ),
        ),
      ],
    );
  }
}
