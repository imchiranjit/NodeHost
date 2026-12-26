import 'dart:async';

import 'package:flutter/material.dart';

import '../../core/ui.dart';
import '../../platform.dart';
import '../package_manager/package_manager_screen.dart';
import '../project_files/file_explorer.dart';
import 'metric_chart.dart';
import 'monitoring_data.dart';
import 'monitoring_settings.dart';

class MonitoringScreen extends StatefulWidget {
  const MonitoringScreen({super.key, this.project});

  final MonitoringMap? project;

  @override
  State<MonitoringScreen> createState() => _MonitoringScreenState();
}

enum _Section { overview, history, storage, alerts }

class _MonitoringScreenState extends State<MonitoringScreen>
    with WidgetsBindingObserver {
  final cursor = NodeHostEventCursor();
  MonitoringMap? snapshot;
  List<MonitoringMap> projects = [], alerts = [], history = [], runs = [];
  StreamSubscription<MonitoringMap>? events;
  Timer? heartbeat;
  _Section section = _Section.overview;
  String? error, jobNotice, scanJob, exportJob, filterProject;
  String type = '', search = '', sort = 'cpu';
  String range = 'LAST_15_MINUTES', metric = 'cpuPercent';
  String historyRole = 'NODE_SERVER', aggregation = 'AVERAGE';
  bool refreshing = false, historyBusy = false, commandBusy = false;
  int requestNumber = 0;

  String? get id => widget.project?['id'] as String?;
  MonitoringMap get scope => {if (id != null) 'projectId': id};
  MonitoringMap? get currentProject => id == null
      ? null
      : projects.where((project) => project['id'] == id).firstOrNull ??
          widget.project;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    historyRole = widget.project?['launchMode'] == 'NPM_SCRIPT'
        ? 'NPM_SCRIPT'
        : 'NODE_SERVER';
    events = NodeHost.events.listen(_onEvent, onError: (Object failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    });
    heartbeat = Timer.periodic(const Duration(seconds: 12), (_) async {
      await _resume();
      if (mounted &&
          section == _Section.history &&
          ModalRoute.of(context)?.isCurrent == true &&
          !historyBusy) {
        await loadHistory(quiet: true);
      }
    });
    WidgetsBinding.instance
        .addPostFrameCallback((_) => _resume(loadProjects: true));
  }

  Future<void> _resume({bool loadProjects = false}) async {
    if (!mounted || ModalRoute.of(context)?.isCurrent == false) return;
    try {
      await monitor('visible');
      await refresh(loadProjects: loadProjects);
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  void _onEvent(MonitoringMap event) {
    if (!mounted || ModalRoute.of(context)?.isCurrent == false) return;
    final eventType = event['type'];
    final resync = cursor.needsSnapshot(event);
    if (eventType == 'monitoring.storageCompleted' ||
        eventType == 'monitoring.exportCompleted') {
      _finishJob(asMap(event['payload']));
    }
    if (resync ||
        eventType == 'monitoring.sampleBatch' ||
        eventType == 'monitoring.alert' ||
        eventType == 'monitoring.storageCompleted' ||
        eventType == 'monitoring.historyCleared' ||
        eventType == 'server.state' ||
        eventType == 'server.exited') {
      unawaited(refresh(
        loadProjects: resync || eventType == 'server.state',
        loadAlerts: resync || eventType == 'monitoring.alert',
      ));
    }
    if (section == _Section.history &&
        (eventType == 'monitoring.historyCleared' ||
            eventType == 'server.exited')) {
      unawaited(loadHistory());
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed)
      unawaited(_resume(loadProjects: true));
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    events?.cancel();
    heartbeat?.cancel();
    super.dispose();
  }

  Future<void> refresh(
      {bool loadProjects = false, bool loadAlerts = false}) async {
    if (refreshing) return;
    refreshing = true;
    try {
      final fetchProjects = loadProjects || projects.isEmpty;
      final fetchAlerts = loadAlerts || snapshot == null;
      final data = await Future.wait([
        monitor(id == null ? 'snapshot' : 'projectSnapshot', scope),
        if (fetchProjects) NodeHost.projects(),
        if (fetchAlerts) monitor('alerts.list', scope),
      ]);
      if (!mounted) return;
      setState(() {
        snapshot = asMap(data.first);
        var index = 1;
        if (fetchProjects) projects = asRows(data[index++]);
        if (fetchAlerts) alerts = asRows(data[index]);
        error = null;
      });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      refreshing = false;
    }
  }

  Future<void> pullRefresh() async {
    await refresh(loadProjects: true, loadAlerts: true);
    if (section == _Section.history) await loadHistory();
    for (final job in [scanJob, exportJob].whereType<String>()) {
      try {
        _finishJob(asMap(await monitor('job', {'jobId': job})));
      } catch (_) {
        if (!mounted) return;
        setState(() {
          if (job == scanJob) scanJob = null;
          if (job == exportJob) exportJob = null;
        });
      }
    }
  }

  void _finishJob(MonitoringMap data) {
    final job = data['jobId'];
    final state = data['state'];
    if (!mounted ||
        state == 'RUNNING' ||
        (job != scanJob && job != exportJob)) {
      return;
    }
    setState(() {
      final action = job == scanJob ? 'Storage scan' : 'Export';
      jobNotice = switch (state) {
        'SUCCEEDED' => '$action completed.',
        'CANCELLED' => '$action cancelled.',
        _ => '$action failed. ${data['errorCode'] ?? ''}',
      };
      if (job == scanJob) scanJob = null;
      if (job == exportJob) exportJob = null;
    });
  }

  Future<void> execute(Future<void> Function() task) async {
    if (commandBusy) return;
    setState(() {
      commandBusy = true;
      error = null;
    });
    try {
      await task();
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => commandBusy = false);
    }
  }

  bool get applicationSeries =>
      historyRole == 'APPLICATION_UID' || historyRole == 'ANDROID_DEVICE';

  MonitoringMap get historyArgs => {
        if (id != null || !applicationSeries && filterProject != null)
          'projectId': id ?? filterProject,
        'includeDevice': applicationSeries,
        'role': historyRole,
        'metric': metric,
        'range': range,
        'aggregation': aggregation,
        'maximumPoints': 300,
      };

  Future<void> loadHistory({bool quiet = false}) async {
    final token = ++requestNumber;
    if (quiet) {
      historyBusy = true;
    } else {
      setState(() => historyBusy = true);
    }
    try {
      final rows = await Future.wait([
        monitor('history', historyArgs),
        if (id != null)
          NodeHost.call('server.getHistory', {'id': id, 'limit': 12}),
      ]);
      if (!mounted || token != requestNumber) return;
      setState(() {
        history = asRows(rows.first);
        if (rows.length > 1) runs = asRows(rows.last);
      });
    } catch (failure) {
      if (mounted && token == requestNumber) {
        setState(() => error = errorMessage(failure));
      }
    } finally {
      if (mounted && token == requestNumber) {
        setState(() => historyBusy = false);
      }
    }
  }

  void select(_Section next) {
    setState(() => section = next);
    if (next == _Section.history) unawaited(loadHistory());
    if (next == _Section.alerts) unawaited(refresh(loadAlerts: true));
  }

  Future<void> open(Widget screen) async {
    await Navigator.of(context).push(MaterialPageRoute(builder: (_) => screen));
    if (mounted) await pullRefresh();
  }

  Future<void> storageScan() => execute(() async {
        final data = asMap(await monitor('storage.scan'));
        if (!mounted) return;
        setState(() {
          scanJob = data['jobId'] as String?;
          jobNotice = null;
        });
        if (scanJob != null) {
          _finishJob(asMap(await monitor('job', {'jobId': scanJob})));
        }
      });

  Future<void> exportHistory(String format) => execute(() async {
        final raw = await monitor('export', {...historyArgs, 'format': format});
        if (!mounted || raw == null) return;
        setState(() {
          exportJob = asMap(raw)['jobId'] as String?;
          jobNotice = null;
        });
        if (exportJob != null) {
          _finishJob(asMap(await monitor('job', {'jobId': exportJob})));
        }
      });

  @override
  Widget build(BuildContext context) {
    final title =
        id == null ? 'Monitoring' : '${currentProject?['name']} · Monitor';
    final disabled = snapshot?['mode'] == 'DISABLED';
    return Scaffold(
      appBar: AppBar(
        title: Text(title),
        actions: [
          if (id != null)
            IconButton(
              tooltip: 'Resource policy',
              icon: const Icon(Icons.rule),
              onPressed: () =>
                  open(MonitoringSettings(projectId: id, policy: true)),
            ),
          IconButton(
            tooltip: 'Monitoring settings',
            icon: const Icon(Icons.tune),
            onPressed: () => open(const MonitoringSettings()),
          ),
        ],
      ),
      body: PageList(onRefresh: pullRefresh, children: [
        if (error != null) ErrorNotice(error!, retry: pullRefresh),
        if (snapshot == null && error == null) const LinearProgressIndicator(),
        if (snapshot != null) ...[
          Wrap(spacing: 8, runSpacing: 4, children: [
            for (final item in _Section.values)
              ChoiceChip(
                label: Text(readableState(item.name)),
                selected: item == section,
                onSelected: (_) => select(item),
              ),
          ]),
          if (jobNotice != null)
            Semantics(liveRegion: true, child: Text(jobNotice!)),
          if (disabled && section == _Section.overview) ...[
            const SectionTitle('Monitoring is disabled'),
            FilledButton.icon(
              onPressed: commandBusy
                  ? null
                  : () => execute(() async {
                        await monitor('start');
                        await _resume();
                      }),
              icon: const Icon(Icons.play_arrow),
              label: const Text('Enable monitoring'),
            ),
          ] else
            ...switch (section) {
              _Section.overview => overview(),
              _Section.history => historyView(),
              _Section.storage => storageView(),
              _Section.alerts => alertView(),
            },
        ],
      ]),
    );
  }

  List<Widget> overview() {
    final all = asRows(snapshot?['processes']);
    final cpuKey = snapshot?['cpuNormalization'] == 'TOTAL_CAPACITY'
        ? 'cpuCapacityPercent'
        : 'cpuPercent';
    final rows = all.where((row) {
      final text =
          '${row['projectName']} ${row['pid']} ${roles[row['processType']]}'
              .toLowerCase();
      return (type.isEmpty || row['processType'] == type) &&
          (filterProject == null || row['projectId'] == filterProject) &&
          text.contains(search.toLowerCase());
    }).toList()
      ..sort((a, b) {
        final key = sort == 'cpu' ? cpuKey : 'memoryRssBytes';
        final left = asMap(asMap(a['metrics'])[key])['value'];
        final right = asMap(asMap(b['metrics'])[key])['value'];
        return (right is num ? right : -1).compareTo(left is num ? left : -1);
      });
    final device = asMap(asMap(snapshot?['device'])['metrics']);
    final network = asMap(asMap(snapshot?['network'])['metrics']);
    final basis =
        cpuKey == 'cpuCapacityPercent' ? 'total capacity' : 'one core';
    final processCounts = <String, int>{};
    for (final row in all) {
      final role = row['processType'].toString();
      processCounts.update(role, (value) => value + 1, ifAbsent: () => 1);
    }
    return [
      const SizedBox(height: 12),
      Text('Last sample · ${clockLabel(snapshot?['timestampMs'])}'),
      if (currentProject != null) projectControls(currentProject!),
      const SectionTitle('Active processes'),
      if (all.isEmpty)
        Text(snapshot?['timestampMs'] == null
            ? 'Waiting for the first sample.'
            : 'No active NodeHost processes.'),
      if (all.isNotEmpty) ...[
        Wrap(spacing: 8, runSpacing: 8, children: [
          for (final entry in processCounts.entries)
            Chip(
                label: Text('${entry.value} ${roles[entry.key] ?? entry.key}')),
        ]),
        const SizedBox(height: 12),
        TextField(
          decoration: const InputDecoration(
              labelText: 'Search processes or PIDs',
              prefixIcon: Icon(Icons.search),
              border: OutlineInputBorder()),
          onChanged: (value) => setState(() => search = value),
        ),
        const SizedBox(height: 12),
        pick('Process type', type, {'': 'All types', ...roles},
            (value) => setState(() => type = value)),
        if (id == null && projects.isNotEmpty)
          projectPicker('Filter by project', () => setState(() {})),
        pick(
            'Sort by',
            sort,
            const {'cpu': 'CPU usage', 'rss': 'Resident memory'},
            (value) => setState(() => sort = value)),
        if (rows.isEmpty) const Text('No processes match these filters.'),
        for (final row in rows)
          _ProcessTile(row: row, cpuKey: cpuKey, basis: basis),
      ],
      if (id == null) ...[
        const SectionTitle('Device overview'),
        if (device.isEmpty) const Text('Waiting for Android device readings.'),
        if (device.isNotEmpty) _MetricGrid(values: device),
        const SectionTitle('Network · NodeHost application-wide'),
        if (network.isEmpty)
          const Text('Waiting for Android network readings.'),
        if (network.isNotEmpty) _MetricGrid(values: network),
        const SectionTitle('Projects'),
        if (projects.isEmpty) const Text('No projects imported.'),
        for (final project in projects.take(100))
          ListTile(
            contentPadding: EdgeInsets.zero,
            leading: const Icon(Icons.folder_outlined),
            title: Text('${project['name']}'),
            subtitle: Text([
              readableState(project['state']),
              if (project['state'] == 'RUNNING')
                uptimeLabel((project['uptimeSeconds'] as num? ?? 0) * 1000),
              if (projectStorage(project['id'] as String)['totalBytes']
                  case final num size)
                formatBytes(size),
              if (alerts.any((alert) =>
                  alert['projectId'] == project['id'] &&
                  alert['status'] == 'ACTIVE'))
                'Active alerts',
            ].join(' · ')),
            trailing: const Icon(Icons.chevron_right),
            onTap: () => open(MonitoringScreen(project: project)),
          ),
      ] else ...[
        const SectionTitle('Project storage'),
        storageSummary(projectStorage(id!)),
        TextButton.icon(
            onPressed: () => select(_Section.storage),
            icon: const Icon(Icons.storage_outlined),
            label: const Text('Open storage analysis')),
      ],
      const SectionTitle('Recent alerts'),
      if (alerts.isEmpty) const Text('No resource alerts recorded.'),
      for (final alert in alerts.take(3)) alertTile(alert, actions: false),
    ];
  }

  Widget projectControls(MonitoringMap project) {
    final state = project['state'];
    final idle = state == 'STOPPED' || state == 'FAILED';
    final canAct =
        !commandBusy && project['jobState'] == null && state != 'STOPPING';
    return Padding(
      padding: const EdgeInsets.only(top: 12),
      child: Wrap(
          spacing: 10,
          runSpacing: 8,
          crossAxisAlignment: WrapCrossAlignment.center,
          children: [
            Chip(label: Text(readableState(state))),
            FilledButton.tonal(
              onPressed: canAct
                  ? () => execute(() async {
                        await NodeHost.call(
                            idle ? 'server.start' : 'server.stop', {'id': id});
                        await refresh(loadProjects: true);
                      })
                  : null,
              child: Text(idle ? 'Start server' : 'Stop server'),
            ),
            if (!idle)
              OutlinedButton(
                onPressed: canAct
                    ? () => execute(() async {
                          await NodeHost.call('server.restart', {'id': id});
                          await refresh(loadProjects: true);
                        })
                    : null,
                child: const Text('Restart'),
              ),
          ]),
    );
  }

  Widget pick(String label, String value, Map<String, String> options,
          ValueChanged<String> change) =>
      Padding(
        padding: const EdgeInsets.only(bottom: 10),
        child: DropdownButtonFormField<String>(
          key: ValueKey('$label:$value'),
          isExpanded: true,
          initialValue: options.containsKey(value) ? value : null,
          decoration: InputDecoration(
              labelText: label, border: const OutlineInputBorder()),
          items: options.entries
              .map((entry) => DropdownMenuItem(
                  value: entry.key,
                  child: Text(entry.value, overflow: TextOverflow.ellipsis)))
              .toList(),
          onChanged: (item) {
            if (item != null) change(item);
          },
        ),
      );

  Widget projectPicker(String label, VoidCallback onChange) =>
      pick(label, filterProject ?? '', {
        '': 'All projects',
        for (final project in projects)
          project['id'] as String: project['name'].toString(),
      }, (value) {
        filterProject = value.isEmpty ? null : value;
        onChange();
      });

  Map<String, String> historyMetrics() {
    final keys = switch (historyRole) {
      'APPLICATION_UID' => ['uidDownloadRate', 'uidUploadRate'],
      'ANDROID_DEVICE' => [
          'availableRamBytes',
          'availableDiskBytes',
          'batteryPercent'
        ],
      'CLOUDFLARED' => [
          'cpuPercent',
          'cpuCapacityPercent',
          'memoryRssBytes',
          'memoryPssBytes',
          'tunnelConnections',
          'tunnelReconnectEpisodes'
        ],
      'NPM_INSTALL' => [
          'cpuPercent',
          'cpuCapacityPercent',
          'memoryRssBytes',
          'memoryPssBytes'
        ],
      _ => [
          'cpuPercent',
          'cpuCapacityPercent',
          'memoryRssBytes',
          'memoryPssBytes',
          'nodeHeapUsed',
          'nodeEventLoopP99Ms',
          'healthResponseMs'
        ],
    };
    return {for (final key in keys) key: metricLabels[key]!};
  }

  List<Widget> historyView() => [
        const SectionTitle('Resource history'),
        if (snapshot?['history'] == false)
          const Text(
              'History recording is paused. Previously retained measurements remain available.'),
        pick('Series', historyRole, {
          ...roles,
          if (id == null) ...{
            'APPLICATION_UID': 'NodeHost application network',
            'ANDROID_DEVICE': 'Android device',
          },
        }, (value) {
          setState(() {
            historyRole = value;
            metric = historyMetrics().keys.first;
          });
          loadHistory();
        }),
        if (id == null && !applicationSeries && projects.isNotEmpty)
          projectPicker('Historical project', loadHistory),
        pick('Metric', metric, historyMetrics(), (value) {
          setState(() => metric = value);
          loadHistory();
        }),
        pick('Time range', range, ranges, (value) {
          setState(() => range = value);
          loadHistory();
        }),
        pick('Aggregation', aggregation, const {
          'AVERAGE': 'Average',
          'MINIMUM': 'Minimum',
          'MAXIMUM': 'Maximum'
        }, (value) {
          setState(() => aggregation = value);
          loadHistory();
        }),
        if (historyBusy)
          const LinearProgressIndicator()
        else
          MetricChart(
              key: ValueKey('$historyRole:$metric:$range'),
              rows: history,
              metric: metric),
        const SizedBox(height: 12),
        Wrap(spacing: 8, runSpacing: 8, children: [
          OutlinedButton.icon(
            onPressed: historyBusy ? null : loadHistory,
            label: const Text('Refresh chart'),
            icon: const Icon(Icons.refresh),
          ),
          for (final format in ['CSV', 'JSON'])
            OutlinedButton.icon(
              onPressed: commandBusy || exportJob != null
                  ? null
                  : () => exportHistory(format),
              label: Text('Export $format'),
              icon: const Icon(Icons.download_outlined),
            ),
        ]),
        if (id != null) ...[
          const SectionTitle('Execution history'),
          if (runs.isEmpty) const Text('No server executions recorded.'),
          for (final run in runs)
            ListTile(
              contentPadding: EdgeInsets.zero,
              title: Text(readableState(run['reason'] ?? run['status'])),
              subtitle: Text(
                  '${clockLabel(run['startedAt'])} · generation ${run['generation']}'),
            ),
        ],
      ];

  MonitoringMap projectStorage(String project) =>
      asMap(asMap(asMap(snapshot?['storage'])['projects'])[project]);

  Widget storageSummary(MonitoringMap data) {
    final bytes = data['totalBytes'];
    if (bytes is! num)
      return const Text('No storage scan saved for this view.');
    return Text(
      '${formatBytes(bytes)} apparent size',
      style: Theme.of(context).textTheme.headlineSmall,
    );
  }

  List<Widget> storageView() {
    final all = asMap(snapshot?['storage']);
    final data = id == null ? all : projectStorage(id!);
    final categories = asMap(data['categories']);
    const labels = {
      'projectSource': 'Project source',
      'nodeModules': 'node_modules',
      'lockfiles': 'Package lockfiles',
      'npmCache': 'npm cache',
      'serverLogs': 'Server logs',
      'tunnelLogs': 'Tunnel storage and logs',
      'fileVersions': 'File versions',
      'trash': 'Project trash',
      'editorDrafts': 'Editor drafts',
      'databaseIncludingMonitoring': 'NodeHost database and journals',
      'runtimeAssets': 'Runtime assets',
      'temporary': 'Temporary files',
      'managedMetadata': 'Other managed files',
    };
    final available = asMap(
        asMap(asMap(snapshot?['device'])['metrics'])['availableDiskBytes']);
    return [
      const SectionTitle('Storage analysis'),
      storageSummary(data),
      if (all.isNotEmpty)
        Text([
          '${clockLabel(all['scannedAtMs'])} · ${readableState(all['quality'])}',
          if (all['stale'] == true) 'Refresh needed',
          if (all['truncated'] == true) 'Scan entry limit reached',
        ].join(' · ')),
      Text(
          'Available device storage · ${metricValue(available['value'], available['unit'])}'),
      if (data['recoverableBytes'] case final num recoverable)
        Text('Potentially recoverable · ${formatBytes(recoverable)}'),
      const SizedBox(height: 12),
      Wrap(spacing: 10, runSpacing: 8, children: [
        FilledButton.icon(
          onPressed: scanJob != null || commandBusy ? null : storageScan,
          icon: const Icon(Icons.storage),
          label: Text(
              scanJob == null ? 'Scan managed storage' : 'Scanning storage…'),
        ),
        if (scanJob != null)
          TextButton(
            onPressed: () => execute(() async {
              await monitor('storage.cancel', {'jobId': scanJob});
            }),
            child: const Text('Cancel scan'),
          ),
      ]),
      if (categories.isNotEmpty) const SectionTitle('Storage categories'),
      for (final entry in categories.entries)
        ListTile(
          contentPadding: EdgeInsets.zero,
          title: Text(labels[entry.key] ?? entry.key),
          trailing: Text(formatBytes(entry.value as num)),
        ),
      if (currentProject case final project?) ...[
        const SectionTitle('Storage management'),
        ListTile(
          contentPadding: EdgeInsets.zero,
          leading: const Icon(Icons.inventory_2_outlined),
          title: const Text('Manage npm cache'),
          onTap: () => open(PackageManagerScreen(project: project)),
        ),
        ListTile(
          contentPadding: EdgeInsets.zero,
          leading: const Icon(Icons.folder_open_outlined),
          title: const Text('Open files, trash and versions'),
          onTap: () => open(FileExplorer(project: project)),
        ),
        ListTile(
          contentPadding: EdgeInsets.zero,
          leading: const Icon(Icons.delete_outline),
          title: const Text('Clear server logs'),
          onTap: () => execute(() async {
            final confirmed = await confirmAction(context, 'Clear server logs',
                'Delete the selected project’s server logs?', 'Clear logs');
            if (confirmed) {
              await NodeHost.call('logs.clear', {'id': id, 'confirmed': true});
              await refresh();
            }
          }),
        ),
      ],
    ];
  }

  List<Widget> alertView() => [
        const SectionTitle('Resource alerts'),
        if (alerts.isEmpty) const Text('No resource alerts recorded.'),
        for (final alert in alerts) alertTile(alert, actions: true),
        if (alerts.isNotEmpty)
          TextButton(
            onPressed: commandBusy
                ? null
                : () => execute(() async {
                      final confirmed = await confirmAction(
                          context,
                          'Clear alert history',
                          'Delete resource alerts for this view?',
                          'Clear alerts');
                      if (confirmed) {
                        await monitor(
                            'alerts.clear', {...scope, 'confirmed': true});
                        await refresh(loadAlerts: true);
                      }
                    }),
            child: const Text('Clear alert history'),
          ),
      ];

  Widget alertTile(MonitoringMap alert, {required bool actions}) {
    final info = [
      readableState(alert['severity']),
      readableState(alert['status']),
      clockLabel(alert['timestampMs']),
      if (alert['action'] != null) readableState(alert['action']),
      if (alert['processGeneration'] != null) '${alert['processGeneration']}',
    ].join(' · ');
    return ListTile(
      contentPadding: EdgeInsets.zero,
      leading: const Icon(Icons.warning_amber_outlined),
      title: Text(readableState(alert['type'])),
      subtitle: Text('$info\n${alert['recommendation']}'),
      trailing: actions && alert['status'] != 'DISMISSED'
          ? PopupMenuButton<String>(
              tooltip: 'Alert actions',
              onSelected: (value) => execute(() async {
                await monitor('alerts.$value', {'alertId': alert['id']});
                await refresh(loadAlerts: true);
              }),
              itemBuilder: (_) => const [
                PopupMenuItem(value: 'acknowledge', child: Text('Acknowledge')),
                PopupMenuItem(value: 'dismiss', child: Text('Dismiss')),
              ],
            )
          : null,
    );
  }
}

class _ProcessTile extends StatelessWidget {
  const _ProcessTile(
      {required this.row, required this.cpuKey, required this.basis});
  final MonitoringMap row;
  final String cpuKey, basis;

  @override
  Widget build(BuildContext context) {
    final metrics = asMap(row['metrics']);
    final cpu = asMap(metrics[cpuKey]);
    final rss = asMap(metrics['memoryRssBytes']);
    final role = roles[row['processType']] ?? row['processType'];
    return Card.filled(
      child: ListTile(
        leading: Icon(row['processType'] == 'CLOUDFLARED'
            ? Icons.cloud_outlined
            : Icons.memory_outlined),
        title: Text('${row['projectName']} · $role'),
        subtitle: Text([
          '${readableState(row['state'])} · PID ${row['pid'] ?? 'unavailable'}',
          'CPU · ${metricValue(cpu['value'], cpu['unit'])} ($basis)',
          'RSS · ${metricValue(rss['value'], rss['unit'])}',
          'Threads · ${asMap(metrics['threads'])['value'] ?? 'unavailable'} · ${uptimeLabel(asMap(metrics['uptimeMs'])['value'])}',
        ].join('\n')),
        trailing: const Icon(Icons.chevron_right),
        onTap: () => Navigator.push(context,
            MaterialPageRoute(builder: (_) => _ProcessInspector(initial: row))),
      ),
    );
  }
}

class _ProcessInspector extends StatefulWidget {
  const _ProcessInspector({required this.initial});
  final MonitoringMap initial;

  @override
  State<_ProcessInspector> createState() => _ProcessInspectorState();
}

class _ProcessInspectorState extends State<_ProcessInspector> {
  late MonitoringMap row = widget.initial;
  StreamSubscription<MonitoringMap>? events;
  String? error;
  bool busy = false;

  @override
  void initState() {
    super.initState();
    events = NodeHost.events.listen((event) {
      if (event['type'] == 'monitoring.sampleBatch' ||
          event['type'] == 'server.exited' ||
          event['type'] == 'snapshot.required') {
        refresh();
      }
    });
  }

  Future<void> refresh() async {
    if (busy) return;
    busy = true;
    try {
      await monitor('visible');
      final data = asMap(await monitor('processSnapshot', {
        'projectId': row['projectId'],
        'generation': row['processGeneration'],
      }));
      if (!mounted) return;
      final matching = asRows(data['processes'])
          .where((entry) => entry['processType'] == row['processType'])
          .firstOrNull;
      setState(() {
        if (matching != null) row = matching;
        error = null;
      });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      busy = false;
    }
  }

  @override
  void dispose() {
    events?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: Text('${row['projectName']}')),
        body: PageList(onRefresh: refresh, children: [
          if (error != null) ErrorNotice(error!),
          SectionTitle(
              roles[row['processType']] ?? row['processType'].toString()),
          Text(
              'Generation ${row['processGeneration']} · ${readableState(row['state'])}'),
          Text(
              'PID ${row['pid'] ?? 'unavailable'} · launcher ${row['launcherPid'] ?? 'unavailable'}'),
          Text(
              'Process group ${row['processGroupId'] ?? 'unavailable'} · sampled ${clockLabel(row['timestampMs'])}'),
          if (asRows(row['relatedProcesses']).isNotEmpty) ...[
            const SectionTitle('Related process identities'),
            for (final related in asRows(row['relatedProcesses']))
              Text(
                  '${readableState(related['processType'])} · PID ${related['pid']}'),
          ],
          if (row['processType'] == 'NPM_SCRIPT')
            const Text(
                'OS counters cover the npm wrapper. Cooperative Node metrics, when available, cover its verified application child.'),
          const SectionTitle('Primary process readings'),
          _MetricGrid(values: asMap(row['metrics'])),
        ]),
      );
}

class _MetricGrid extends StatelessWidget {
  const _MetricGrid({required this.values});
  final MonitoringMap values;

  @override
  Widget build(BuildContext context) =>
      LayoutBuilder(builder: (context, limits) {
        final split = limits.maxWidth >= 580;
        final width = split ? (limits.maxWidth - 12) / 2 : limits.maxWidth;
        return Wrap(spacing: 12, runSpacing: 8, children: [
          for (final entry in values.entries)
            SizedBox(
              width: width,
              child: _MetricValue(
                  label: metricLabels[entry.key] ?? entry.key,
                  metric: asMap(entry.value)),
            ),
        ]);
      });
}

class _MetricValue extends StatelessWidget {
  const _MetricValue({required this.label, required this.metric});
  final String label;
  final MonitoringMap metric;

  @override
  Widget build(BuildContext context) {
    final source = metric['source']?.toString();
    final quality = readableState(metric['quality']);
    final details = [
      quality,
      if (source != null) source,
      if (metric['reason'] case final String reason) readableState(reason),
    ].join(' · ');
    return ListTile(
      contentPadding: const EdgeInsets.symmetric(horizontal: 12),
      tileColor: Theme.of(context).colorScheme.surfaceContainerLow,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(10)),
      title: Text(label),
      subtitle: Text(details),
      trailing: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 112),
        child: Text(metricValue(metric['value'], metric['unit']),
            textAlign: TextAlign.end),
      ),
    );
  }
}
