import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../core/ui.dart';
import '../../platform.dart';

class LogsScreen extends StatefulWidget {
  const LogsScreen(
      {super.key, required this.project, this.tunnel = false, this.runId});
  final Map<String, dynamic> project;
  final bool tunnel;
  final String? runId;

  @override
  State<LogsScreen> createState() => _LogsScreenState();
}

class _LogsScreenState extends State<LogsScreen> {
  final scroll = ScrollController();
  StreamSubscription<Map<String, dynamic>>? subscription;
  Timer? poll, debounce;
  String logs = '', query = '';
  String? stream, error;
  bool paused = false, busy = false, loading = true;
  int dropped = 0;
  Map<String, dynamic> get args => {
        'id': widget.project['id'],
        'query': query,
        'stream': stream,
        'runId': widget.runId,
      };

  @override
  void initState() {
    super.initState();
    refresh();
    subscription = NodeHost.events.listen((event) {
      if (event['type'] != 'log.batch' ||
          event['projectId'] != widget.project['id']) return;
      final lost = (event['payload'] as Map)['dropped'] as int? ?? 0;
      if (lost > 0 && mounted) setState(() => dropped += lost);
      debounce?.cancel();
      debounce = Timer(const Duration(milliseconds: 250), refresh);
    }, onError: (_) {});
    poll = Timer.periodic(const Duration(seconds: 3), (_) => refresh());
  }

  Future<void> refresh() async {
    if (busy) return;
    busy = true;
    try {
      var value = await NodeHost.call(
          widget.tunnel ? 'tunnel.logs.read' : 'logs.search', args) as String;
      if (widget.tunnel && query.isNotEmpty) {
        value = value
            .split('\n')
            .where((line) => line.toLowerCase().contains(query.toLowerCase()))
            .join('\n');
      }
      if (mounted) {
        setState(() {
          logs = value;
          loading = false;
          error = null;
        });
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted && scroll.hasClients && !paused)
            scroll.jumpTo(scroll.position.maxScrollExtent);
        });
      }
    } catch (failure) {
      if (mounted)
        setState(() {
          loading = false;
          error = errorMessage(failure);
        });
    } finally {
      busy = false;
    }
  }

  Future<void> export() async {
    try {
      final uri = await NodeHost.call(
          'text.exportDestination', {'name': 'nodehost-logs.txt'});
      if (uri == null) return;
      final text =
          widget.tunnel ? logs : await NodeHost.call('logs.export', args);
      await NodeHost.call('text.write', {'uri': uri, 'text': text});
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> clear() async {
    if (!await confirmAction(
        context,
        'Clear project logs?',
        'All retained server and npm logs for this project will be deleted.',
        'Clear logs')) return;
    try {
      await NodeHost.call('logs.clear', {...args, 'confirmed': true});
      await refresh();
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  @override
  void dispose() {
    subscription?.cancel();
    poll?.cancel();
    debounce?.cancel();
    scroll.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return Scaffold(
      appBar:
          AppBar(title: Text(widget.tunnel ? 'Tunnel logs' : 'Logs'), actions: [
        IconButton(
            tooltip: paused ? 'Resume autoscroll' : 'Pause autoscroll',
            onPressed: () {
              setState(() => paused = !paused);
              if (!paused) refresh();
            },
            icon: Icon(paused ? Icons.play_arrow : Icons.pause)),
        PopupMenuButton<String>(
          tooltip: 'Log actions',
          itemBuilder: (_) => [
            const PopupMenuItem(value: 'copy', child: Text('Copy shown logs')),
            const PopupMenuItem(
                value: 'export', child: Text('Export redacted logs')),
            if (!widget.tunnel)
              const PopupMenuItem(
                  value: 'clear', child: Text('Clear project logs')),
          ],
          onSelected: (value) {
            if (value == 'copy') Clipboard.setData(ClipboardData(text: logs));
            if (value == 'export') export();
            if (value == 'clear') clear();
          },
        ),
      ]),
      body: Column(children: [
        Padding(
          padding: const EdgeInsets.all(12),
          child: TextField(
            decoration: const InputDecoration(
                labelText: 'Search logs',
                prefixIcon: Icon(Icons.search),
                border: OutlineInputBorder()),
            onChanged: (value) {
              query = value;
              debounce?.cancel();
              debounce = Timer(const Duration(milliseconds: 180), refresh);
            },
          ),
        ),
        if (!widget.tunnel)
          DropdownButton<String>(
            value: stream ?? 'all',
            items: {
              'all': 'All streams',
              'stdout': 'stdout',
              'stderr': 'stderr',
              'manager': 'Manager',
              'npm.stdout': 'npm stdout',
              'npm.stderr': 'npm stderr'
            }
                .entries
                .map((entry) => DropdownMenuItem(
                    value: entry.key, child: Text(entry.value)))
                .toList(),
            onChanged: (value) {
              setState(() => stream = value == 'all' ? null : value);
              refresh();
            },
          ),
        if (error != null) ErrorNotice(error!, retry: refresh),
        if (dropped > 0) Text('$dropped log entries dropped'),
        if (loading)
          const LinearProgressIndicator(semanticsLabel: 'Loading logs'),
        Expanded(
            child: ColoredBox(
          color: colors.surfaceContainerLow,
          child: SizedBox.expand(
              child: SingleChildScrollView(
            controller: scroll,
            padding: const EdgeInsets.all(16),
            child: SelectableText(logs.isEmpty ? 'No matching logs.' : logs,
                style: TextStyle(
                    fontFamily: 'monospace',
                    fontSize: 13,
                    color: colors.onSurface)),
          )),
        )),
      ]),
    );
  }
}
