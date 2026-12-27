import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../core/ui.dart';
import '../source_control/source_control_screen.dart';
import '../../platform.dart';
import '../terminal/terminal_screen.dart';
import '../terminal/terminal_api.dart';
import '../../remote_access.dart';
import '../environment/environment_screen.dart';
import '../logs/logs_screen.dart';
import '../monitoring/monitoring_screen.dart';
import '../package_manager/package_manager_screen.dart';
import '../project_files/file_explorer.dart';
import '../project_settings/launch_screen.dart';
import '../project_settings/management_screen.dart';

class ServerDetails extends StatefulWidget {
  const ServerDetails({super.key, required this.initial});
  final Map<String, dynamic> initial;

  @override
  State<ServerDetails> createState() => _ServerDetailsState();
}

class _ServerDetailsState extends State<ServerDetails> {
  late Map<String, dynamic> project = widget.initial;
  StreamSubscription<Map<String, dynamic>>? subscription;
  Timer? timer;
  String? error;
  bool busy = false, refreshing = false;
  String get id => widget.initial['id'] as String;

  @override
  void initState() {
    super.initState();
    subscription = NodeHost.events
        .where((event) =>
            event['type'] != 'log.batch' &&
            (event['projectId'] == id || event['type'] == 'snapshot.required'))
        .listen((_) => refresh(), onError: (_) {});
    timer = Timer.periodic(const Duration(seconds: 4), (_) => refresh());
    refresh();
  }

  Future<void> refresh() async {
    if (refreshing) return;
    refreshing = true;
    try {
      final data = (await NodeHost.projects())
          .where((project) => project['id'] == id)
          .firstOrNull;
      if (mounted && data != null) setState(() => project = data);
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      refreshing = false;
    }
  }

  Future<void> action(String method,
      [Map<String, dynamic> args = const {}]) async {
    if (busy) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      await NodeHost.call(method, {'id': id, ...args});
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => busy = false);
      await refresh();
    }
  }

  Future<void> open(Widget widget) async {
    await Navigator.of(context).push(MaterialPageRoute(builder: (_) => widget));
    await refresh();
  }

  Future<void> edit() async {
    final config = await Navigator.of(context).push<Map<String, dynamic>>(
      MaterialPageRoute(builder: (_) => LaunchScreen(project: project)),
    );
    if (config != null && mounted)
      await action('server.configure', {'config': config});
  }

  Future<void> export() async {
    if (!await confirmAction(
        context,
        'Export source ZIP?',
        'Source files can contain values entered directly in the project.',
        'Export ZIP')) return;
    try {
      final uri = await NodeHost.call('project.exportDestination', {'id': id});
      if (uri != null && mounted) await action('project.export', {'uri': uri});
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> delete() async {
    try {
      Future<List<TerminalRow>> liveTerminals() async =>
          (await TerminalApi.sessions())
              .where((row) => row['projectId'] == id && TerminalApi.active(row))
              .toList();
      final live = await liveTerminals();
      if (!mounted) return;
      if (!await confirmAction(
          context,
          'Delete project?',
          'Source, configuration, logs and history will be permanently removed.'
              '${live.isEmpty ? '' : ' This also closes ${live.length} live project terminal sessions.'}',
          'Delete')) return;
      if (live.isNotEmpty) {
        await TerminalApi.call(
            'closeProject', {'projectId': id, 'confirmed': true});
        for (var check = 0;
            check < 25 && (await liveTerminals()).isNotEmpty;
            check++) {
          await Future<void>.delayed(const Duration(milliseconds: 120));
        }
      }
      if (!mounted) return;
      await NodeHost.call('project.delete', {'id': id});
      if (mounted) Navigator.pop(context);
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  @override
  void dispose() {
    subscription?.cancel();
    timer?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final state = project['state'];
    final idle = {'STOPPED', 'FAILED'}.contains(state);
    final installing = project['jobState'] == 'INSTALLING';
    final canEdit = idle && !installing && !busy;
    final health = NodeHost.map(project['health'] ?? {});
    final endpoint = 'http://127.0.0.1:${project['port']}';
    final retry = (project['nextRetryMs'] as num?)?.toDouble();
    return Scaffold(
      appBar: AppBar(
        title: Text('${project['name']}'),
        actions: [
          PopupMenuButton<String>(
            tooltip: 'Project actions',
            enabled: canEdit,
            itemBuilder: (_) => const [
              PopupMenuItem(value: 'export', child: Text('Export source ZIP')),
              PopupMenuItem(value: 'delete', child: Text('Delete project')),
            ],
            onSelected: (item) {
              if (item == 'export') export();
              if (item == 'delete') delete();
            },
          ),
        ],
      ),
      body: PageList(onRefresh: refresh, children: [
        if (error != null) ErrorNotice(error!),
        if (project['error'] != null) ErrorNotice('${project['error']}'),
        Text(readableState(state),
            style: Theme.of(context).textTheme.headlineMedium),
        if (retry != null)
          Text(
              'Attempt ${project['retryAttempt']} in ${(retry / 1000).ceil()}s · ${readableState(project['restartReason'])}'),
        ListTile(
          contentPadding: EdgeInsets.zero,
          title: Text(endpoint),
          subtitle: Text(idle
              ? 'Configured local origin'
              : 'Uptime ${project['uptimeSeconds']}s'),
          trailing: IconButton(
              tooltip: 'Copy local URL',
              onPressed: () => Clipboard.setData(ClipboardData(text: endpoint)),
              icon: const Icon(Icons.copy)),
        ),
        Wrap(spacing: 8, runSpacing: 8, children: [
          FilledButton.icon(
            icon: Icon(idle ? Icons.play_arrow : Icons.stop),
            label: Text(idle ? 'Start server' : 'Stop server'),
            onPressed: busy || installing || state == 'STOPPING'
                ? null
                : () => action(idle ? 'server.start' : 'server.stop'),
          ),
          if (!idle)
            OutlinedButton.icon(
                icon: const Icon(Icons.restart_alt),
                label: const Text('Restart'),
                onPressed: busy || state == 'STOPPING'
                    ? null
                    : () => action('server.restart')),
        ]),
        FilledButton.tonalIcon(
          icon: const Icon(Icons.folder_open),
          label: const Text('Files'),
          onPressed: () => open(FileExplorer(project: project)),
        ),
        FilledButton.tonalIcon(
          icon: const Icon(Icons.monitor_heart_outlined),
          label: const Text('Monitor'),
          onPressed: () => open(MonitoringScreen(project: project)),
        ),
        FilledButton.tonalIcon(
          icon: const Icon(Icons.account_tree_outlined),
          label: const Text('Source Control'),
          onPressed: () => open(SourceControlScreen(project: project)),
        ),
        if (project['launchError'] case final String issue) ErrorNotice(issue),
        const SectionTitle('Configuration'),
        routeTile(
            Icons.code,
            'Launch configuration',
            project['launchMode'] == 'NPM_SCRIPT'
                ? 'npm run ${project['scriptName']}'
                : '${project['entryPoint'] ?? project['entryPath']}',
            canEdit ? edit : null),
        routeTile(
            Icons.key_outlined,
            'Environment',
            'Profiles, variables, and secrets',
            () => open(EnvironmentScreen(id: id))),
        routeTile(
            Icons.restart_alt,
            'Recovery & timeouts',
            readableState(
                (project['restartPolicy'] as Map?)?['mode'] ?? 'NEVER'),
            canEdit
                ? () => open(ManagementScreen(
                    project: project, section: ManagementSection.recovery))
                : null),
        routeTile(
            Icons.power_settings_new,
            'Boot restoration',
            project['autoStartOnBoot'] == true ? 'Opted in' : 'Off',
            canEdit
                ? () => open(ManagementScreen(
                    project: project, section: ManagementSection.boot))
                : null),
        if (!canEdit)
          const Text(
              'Stop the server and wait for jobs to finish to edit launch, recovery, or boot settings.'),
        routeTile(
            Icons.terminal,
            'Terminal',
            'Open or reconnect to project sessions',
            () => openTerminal(context, project: project)),
        const SectionTitle('Dependencies'),
        routeTile(
            Icons.inventory_2_outlined,
            'Package manager',
            'Browse, install and manage npm packages',
            () => open(PackageManagerScreen(project: project))),
        Text(readableState(project['dependencyState'])),
        if (installing)
          const LinearProgressIndicator(
              semanticsLabel: 'Installing dependencies'),
        Wrap(spacing: 8, children: [
          OutlinedButton(
              onPressed: busy || !installing && !idle
                  ? null
                  : () => action(installing ? 'deps.cancel' : 'deps.install'),
              child:
                  Text(installing ? 'Cancel install' : 'Install dependencies')),
          TextButton(
              onPressed: busy ? null : () => action('deps.verify'),
              child: const Text('Refresh dependency status')),
        ]),
        const SectionTitle('Monitoring'),
        routeTile(
            Icons.health_and_safety_outlined,
            'Local health',
            readableState(health['status']),
            canEdit
                ? () => open(ManagementScreen(
                    project: project, section: ManagementSection.health))
                : null),
        if (health['responseMs'] != null)
          Text('Last probe took ${health['responseMs']} ms'),
        if (health['lastSuccessAt'] case final int time)
          Text(
              'Last successful check ${DateTime.fromMillisecondsSinceEpoch(time).toLocal()}'),
        if (health['error'] != null) Text('${health['error']}'),
        if (!idle && !installing)
          TextButton(
              onPressed: busy || state == 'STOPPING' || state == 'RESTARTING'
                  ? null
                  : () => action('server.checkHealth'),
              child: const Text('Check local health now')),
        routeTile(
            Icons.public,
            'Cloudflare Tunnel',
            readableState(project['tunnelPhase']),
            () => open(RemoteAccessScreen(
                  project: project,
                  openLogs: () =>
                      open(LogsScreen(project: project, tunnel: true)),
                ))),
        routeTile(
            Icons.history,
            'Execution history',
            'Exit status, duration, and retry attempts',
            () => open(HistoryScreen(project: project))),
        routeTile(
            Icons.terminal,
            'Server logs',
            'Search stdout, stderr, and npm output',
            () => open(LogsScreen(project: project))),
      ]),
    );
  }

  Widget routeTile(
          IconData icon, String title, String subtitle, VoidCallback? tap) =>
      ListTile(
        contentPadding: EdgeInsets.zero,
        leading: Icon(icon),
        title: Text(title),
        subtitle: Text(subtitle),
        onTap: tap,
        trailing: tap == null ? null : const Icon(Icons.chevron_right),
      );
}

class HistoryScreen extends StatefulWidget {
  const HistoryScreen({super.key, required this.project});
  final Map<String, dynamic> project;

  @override
  State<HistoryScreen> createState() => _HistoryScreenState();
}

class _HistoryScreenState extends State<HistoryScreen> {
  List<Map<String, dynamic>>? history;
  String? error;
  StreamSubscription<Map<String, dynamic>>? subscription;
  Map<String, dynamic> get args => {'id': widget.project['id']};

  @override
  void initState() {
    super.initState();
    refresh();
    subscription = NodeHost.events
        .where((event) =>
            event['type'] == 'server.runHistory' &&
            event['projectId'] == widget.project['id'])
        .listen((_) => refresh(), onError: (_) {});
  }

  Future<void> refresh() async {
    try {
      final rows =
          NodeHost.maps(await NodeHost.call('server.getHistory', args));
      if (mounted)
        setState(() {
          history = rows;
          error = null;
        });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> clear() async {
    if (!await confirmAction(
        context,
        'Clear completed runs?',
        'This removes old execution records for this project.',
        'Clear history')) return;
    try {
      await NodeHost.call('server.clearHistory', {...args, 'confirmed': true});
      await refresh();
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  @override
  void dispose() {
    subscription?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('Execution history'), actions: [
          IconButton(
              tooltip: 'Clear completed runs',
              onPressed: history?.isNotEmpty == true ? clear : null,
              icon: const Icon(Icons.delete_outline)),
        ]),
        body: PageList(onRefresh: refresh, children: [
          if (error != null) ErrorNotice(error!, retry: refresh),
          if (history == null && error == null)
            const LinearProgressIndicator(semanticsLabel: 'Loading history'),
          if (history?.isEmpty == true)
            const Text('Run this server to see its execution history.'),
          for (final row in history ?? [])
            ListTile(
              title: Text(
                  '${readableState(row['status'])} · ${DateTime.fromMillisecondsSinceEpoch(row['startedAt'] as int).toLocal()}'),
              subtitle: Text(
                  'Port ${row['port']} · ${row['uptimeMs'] == null ? 'Duration unavailable' : '${(row['uptimeMs'] as int) ~/ 1000}s'}'
                  '${row['exitCode'] == null ? '' : ' · Exit ${row['exitCode']}'} · Attempt ${row['restartCount']}'
                  '${row['reason'] == null ? '' : '\n${readableState(row['reason'])}'}'
                  '${row['health'] == null ? '' : ' · ${readableState(row['health'])}'}'),
              trailing: const Icon(Icons.chevron_right),
              onTap: () => Navigator.of(context).push(MaterialPageRoute(
                  builder: (_) => LogsScreen(
                      project: widget.project, runId: row['id'] as String))),
            ),
        ]),
      );
}
