import 'dart:async';

import 'package:flutter/material.dart';

import '../../core/ui.dart';
import '../../platform.dart';
import '../terminal/terminal_screen.dart';
import '../media_tools/media_tools_screen.dart';
import '../monitoring/monitoring_screen.dart';
import '../project_settings/launch_screen.dart';
import '../server_details/server_details.dart';
import '../settings/settings_screen.dart';
import '../source_control/git_api.dart';
import '../source_control/git_import.dart';

class Dashboard extends StatefulWidget {
  const Dashboard({super.key});

  @override
  State<Dashboard> createState() => _DashboardState();
}

class _DashboardState extends State<Dashboard> with WidgetsBindingObserver {
  List<Map<String, dynamic>> projects = [];
  final selected = <String>{};
  final pending = <String>{};
  StreamSubscription<Map<String, dynamic>>? subscription;
  Timer? fallback, debounce;
  Map<String, dynamic>? batch;
  Map<String, dynamic>? runtime;
  String? error;
  String query = '', filter = 'Any';
  bool loading = true, refreshing = false, importing = false, selecting = false;
  bool bulkSubmitting = false;
  int? lastSequence;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    connect();
    refresh();
    fallback = Timer.periodic(const Duration(seconds: 2), (_) {
      if (!mounted) return;
      if (subscription == null) connect();
      if (batch?['finished'] == false ||
          projects.any((p) => p['state'] == 'RESTARTING')) {
        refresh();
      }
    });
  }

  void connect() {
    subscription = NodeHost.events.listen((event) {
      final sequence = event['sequence'] as int?;
      final missed = lastSequence != null && sequence != lastSequence! + 1;
      lastSequence = sequence;
      if (!missed && event['type'] == 'log.batch') return;
      debounce?.cancel();
      debounce = Timer(const Duration(milliseconds: 120), refresh);
    }, onError: (Object error) {
      subscription?.cancel();
      subscription = null;
      refresh();
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) refresh();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    subscription?.cancel();
    fallback?.cancel();
    debounce?.cancel();
    super.dispose();
  }

  Future<void> refresh() async {
    if (refreshing) return;
    refreshing = true;
    try {
      final data = await NodeHost.projects();
      final info = runtime ?? NodeHost.map(await NodeHost.call('runtime.info'));
      final id = batch?['jobId'];
      final current = id == null || batch?['finished'] == true
          ? batch
          : NodeHost.map(await NodeHost.call('job.get', {'jobId': id}));
      if (mounted)
        setState(() {
          projects = data;
          runtime = info;
          batch = current;
          selected.retainAll(data.map((p) => p['id'] as String));
          loading = false;
          error = null;
        });
    } catch (failure) {
      if (mounted)
        setState(() {
          loading = false;
          error = errorMessage(failure);
        });
    } finally {
      refreshing = false;
    }
  }

  void toast(String text) {
    if (mounted)
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(text)));
  }

  Future<void> action(String method, String id) async {
    if (!pending.add(id)) return;
    setState(() {});
    try {
      await NodeHost.call(method, {'id': id});
    } catch (failure) {
      toast(errorMessage(failure));
    } finally {
      if (mounted) setState(() => pending.remove(id));
      await refresh();
    }
  }

  Future<void> bulk(String operation) async {
    final ids = selecting ? selected.toList() : null;
    final target =
        ids == null ? 'all projects' : '${ids.length} selected projects';
    if (operation != 'start' &&
        !await confirmAction(
          context,
          '${readableState(operation)} $target?',
          'This also stops any associated tunnel connectors.',
          readableState(operation),
        )) return;
    if (!mounted) return;
    setState(() => bulkSubmitting = true);
    try {
      final result = NodeHost.map(await NodeHost.call(
          'server.${operation}All', {if (ids != null) 'ids': ids}));
      if (mounted) setState(() => batch = result);
      await refresh();
    } catch (failure) {
      toast(errorMessage(failure));
    } finally {
      if (mounted) setState(() => bulkSubmitting = false);
    }
  }

  Future<void> addProject() async {
    final mode = await showDialog<String>(
      context: context,
      builder: (context) => SimpleDialog(
        title: const Text('Add project'),
        children: [
          for (final option in const {
            'zip': 'Import ZIP',
            'git': 'Clone Git repository',
            'github': 'Import from GitHub',
            'empty': 'Initialize empty project',
          }.entries)
            SimpleDialogOption(
              onPressed: () => Navigator.pop(context, option.key),
              child: Padding(
                  padding: const EdgeInsets.symmetric(vertical: 8),
                  child: Text(option.value)),
            ),
        ],
      ),
    );
    if (!mounted || mode == null) return;
    if (mode == 'zip') return importProject();
    final repository = mode == 'github'
        ? await gitPage<GitRow>(
            context, const GitHubScreen(selectRepository: true))
        : null;
    if (!mounted || (mode == 'github' && repository == null)) return;
    final result = await gitPage<GitRow>(context,
        GitImportScreen(repository: repository, empty: mode == 'empty'));
    if (!mounted || result == null) return;
    toast('Project imported');
    if (result['install'] == true)
      await action('deps.install', result['id'] as String);
    await refresh();
  }

  Future<void> importProject() async {
    setState(() => importing = true);
    String? inspection;
    try {
      final uri = await NodeHost.call('project.pick');
      if (uri == null) return;
      final metadata =
          NodeHost.map(await NodeHost.call('project.inspect', {'uri': uri}));
      inspection = metadata['inspectionId'] as String;
      if (!mounted) return;
      final config = await Navigator.of(context).push<Map<String, dynamic>>(
        MaterialPageRoute(
            builder: (_) => LaunchScreen(project: metadata, importing: true)),
      );
      if (config == null) return;
      final id = await NodeHost.call(
          'project.commit', {'inspectionId': inspection, 'config': config});
      inspection = null;
      toast('Project imported');
      if (config['install'] == true && metadata['hasDependencies'] == true)
        await action('deps.install', id as String);
      await refresh();
    } catch (failure) {
      toast(errorMessage(failure));
    } finally {
      if (inspection != null) {
        try {
          await NodeHost.call('project.discard', {'inspectionId': inspection});
        } catch (_) {}
      }
      if (mounted) setState(() => importing = false);
    }
  }

  void select(String id) => setState(() {
        if (!selected.add(id)) selected.remove(id);
      });

  @override
  Widget build(BuildContext context) {
    final visible = projects.where(
      (project) =>
          (filter == 'Any' || filter == project['state']) &&
          '${project['name']} ${project['port']}'
              .toLowerCase()
              .contains(query.toLowerCase()),
    );
    final counts = <String, int>{
      'Projects': projects.length,
      'Running': projects
          .where((p) => {'RUNNING', 'UNHEALTHY'}.contains(p['state']))
          .length,
      'Healthy': projects
          .where((p) => (p['health'] as Map?)?['status'] == 'HEALTHY')
          .length,
      'Failed': projects.where((p) => p['state'] == 'FAILED').length,
      'Tunnels': projects
          .where((p) => {'STARTING', 'CONNECTED', 'RECONNECTING', 'STOPPING'}
              .contains(p['tunnelPhase']))
          .length,
      'Jobs': projects.where((p) => p['jobState'] != null).length +
          (batch?['finished'] == false ? 1 : 0),
    };
    final available = !bulkSubmitting &&
        batch?['finished'] != false &&
        (selecting ? selected.isNotEmpty : projects.isNotEmpty);
    return Scaffold(
      appBar: AppBar(
        title: Text(selecting ? '${selected.length} selected' : 'NodeHost'),
        actions: [
          if (!selecting)
            IconButton(
              tooltip: 'Terminal',
              icon: const Icon(Icons.terminal),
              onPressed: () => openTerminal(context),
            ),
          if (!selecting)
            IconButton(
              tooltip: 'Monitoring',
              icon: const Icon(Icons.monitor_heart_outlined),
              onPressed: () => Navigator.of(context).push(
                  MaterialPageRoute(builder: (_) => const MonitoringScreen())),
            ),
          if (!selecting)
            IconButton(
              tooltip: 'Media Tools',
              icon: const Icon(Icons.video_library_outlined),
              onPressed: () => Navigator.of(context).push(
                  MaterialPageRoute(builder: (_) => const MediaToolsScreen())),
            ),
          IconButton(
            tooltip: selecting ? 'Exit selection' : 'Select projects',
            icon: Icon(selecting ? Icons.close : Icons.checklist),
            onPressed: () => setState(() {
              selecting = !selecting;
              selected.clear();
            }),
          ),
          IconButton(
            tooltip: 'Settings',
            icon: const Icon(Icons.settings_outlined),
            onPressed: () async {
              await Navigator.of(context).push(
                  MaterialPageRoute(builder: (_) => const SettingsScreen()));
              if (mounted) {
                runtime = null;
                await refresh();
              }
            },
          ),
        ],
      ),
      floatingActionButton: selecting
          ? null
          : FloatingActionButton.extended(
              onPressed: importing ? null : addProject,
              icon: importing
                  ? const SizedBox.square(
                      dimension: 20,
                      child: CircularProgressIndicator(strokeWidth: 2))
                  : const Icon(Icons.add),
              label: Text(importing ? 'Importing…' : 'Add project'),
            ),
      body: loading
          ? const Center(
              child:
                  CircularProgressIndicator(semanticsLabel: 'Loading projects'))
          : PageList(
              onRefresh: refresh,
              bottom: 100,
              children: [
                if (error != null) ErrorNotice(error!, retry: refresh),
                if (runtime != null && runtime?['available'] != true)
                  const ErrorNotice(
                      'The Android Node runtime is unavailable. See Runtime in Settings.'),
                LayoutBuilder(builder: (context, constraints) {
                  final columns = constraints.maxWidth >= 580
                      ? 6
                      : constraints.maxWidth >= 280
                          ? 3
                          : 2;
                  return Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: counts.entries
                        .map((entry) => SizedBox(
                              width:
                                  (constraints.maxWidth - (columns - 1) * 8) /
                                      columns,
                              child: DecoratedBox(
                                decoration: BoxDecoration(
                                    color: Theme.of(context)
                                        .colorScheme
                                        .surfaceContainer,
                                    borderRadius: BorderRadius.circular(12)),
                                child: Padding(
                                  padding: const EdgeInsets.symmetric(
                                      horizontal: 12, vertical: 8),
                                  child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        Text('${entry.value}',
                                            style: Theme.of(context)
                                                .textTheme
                                                .headlineSmall),
                                        Text(entry.key,
                                            style: Theme.of(context)
                                                .textTheme
                                                .labelLarge),
                                      ]),
                                ),
                              ),
                            ))
                        .toList(),
                  );
                }),
                const SectionTitle('Projects'),
                TextField(
                    onChanged: (value) => setState(() => query = value),
                    decoration: const InputDecoration(
                        prefixIcon: Icon(Icons.search),
                        labelText: 'Search name or port',
                        border: OutlineInputBorder())),
                const SizedBox(height: 8),
                Wrap(
                    spacing: 8,
                    crossAxisAlignment: WrapCrossAlignment.center,
                    children: [
                      SizedBox(
                          width: MediaQuery.textScalerOf(context)
                              .scale(100)
                              .clamp(118.0, 220.0)
                              .toDouble(),
                          child: DropdownButton<String>(
                            isExpanded: true,
                            value: filter,
                            onChanged: (value) =>
                                setState(() => filter = value!),
                            items: [
                              'Any',
                              'RUNNING',
                              'STOPPED',
                              'STARTING',
                              'STOPPING',
                              'FAILED',
                              'UNHEALTHY',
                              'RESTARTING'
                            ]
                                .map((state) => DropdownMenuItem(
                                    value: state,
                                    child: Text(
                                        state == 'Any'
                                            ? 'All statuses'
                                            : readableState(state),
                                        overflow: TextOverflow.ellipsis)))
                                .toList(),
                          )),
                      for (final operation in ['start', 'stop', 'restart'])
                        TextButton(
                            onPressed: available ? () => bulk(operation) : null,
                            child: Text(
                                '${readableState(operation)} ${selecting ? 'selected' : 'all'}')),
                    ]),
                if (batch case final current?)
                  _BatchStatus(
                    current: current,
                    names: {
                      for (final project in projects)
                        project['id'] as String: project['name'] as String
                    },
                  ),
                if (visible.isEmpty && error == null)
                  Padding(
                    padding: const EdgeInsets.symmetric(vertical: 24),
                    child: Text(projects.isEmpty
                        ? 'Import a trusted ZIP containing package.json to get started.'
                        : 'No matching projects.'),
                  ),
                for (final project in visible) projectTile(project),
              ],
            ),
    );
  }

  Widget projectTile(Map<String, dynamic> project) {
    final id = project['id'] as String;
    final idle = {'STOPPED', 'FAILED'}.contains(project['state']);
    final installing = project['jobState'] == 'INSTALLING';
    final retry = (project['nextRetryMs'] as num?)?.toDouble();
    final status = installing
        ? 'Installing dependencies'
        : readableState(project['state']);
    return Card(
      clipBehavior: Clip.antiAlias,
      child: ListTile(
        onLongPress: () {
          if (!selecting) setState(() => selecting = true);
          select(id);
        },
        selected: selected.contains(id),
        leading: selecting
            ? Checkbox(
                value: selected.contains(id),
                onChanged: (_) => select(id),
                semanticLabel: 'Select ${project['name']}',
              )
            : const Icon(Icons.dns_outlined),
        title: Text('${project['name']}',
            style: Theme.of(context).textTheme.titleMedium),
        subtitle: Text(
            '$status · Port ${project['port']}${retry == null ? '' : ' · Retry in ${(retry / 1000).ceil()}s'}'
            '${project['error'] == null ? '' : '\n${project['error']}'}'),
        onTap: selecting
            ? () => select(id)
            : () async {
                await Navigator.of(context).push(MaterialPageRoute(
                    builder: (_) => ServerDetails(initial: project)));
                await refresh();
              },
        trailing: selecting
            ? null
            : IconButton(
                tooltip: installing
                    ? 'Cancel installation'
                    : idle
                        ? 'Start ${project['name']}'
                        : 'Stop ${project['name']}',
                onPressed:
                    pending.contains(id) || project['state'] == 'STOPPING'
                        ? null
                        : () => action(
                            installing
                                ? 'deps.cancel'
                                : idle
                                    ? 'server.start'
                                    : 'server.stop',
                            id),
                icon: Icon(installing
                    ? Icons.close
                    : idle
                        ? Icons.play_arrow
                        : Icons.stop),
              ),
      ),
    );
  }
}

class _BatchStatus extends StatelessWidget {
  const _BatchStatus({required this.current, required this.names});
  final Map<String, dynamic> current;
  final Map<String, String> names;

  @override
  Widget build(BuildContext context) {
    final completed = current['completed'] as int;
    final total = current['total'] as int;
    final failed = NodeHost.map(current['failed']);
    if (current['finished'] != true) {
      return ListTile(
        title:
            Text('${readableState(current['action'])} · $completed of $total'),
        subtitle: LinearProgressIndicator(
            value: total == 0 ? null : completed / total),
      );
    }
    return ExpansionTile(
      title: Text(
          '${current['action'] == 'RESTORE' ? 'Restore' : readableState(current['action'])} complete'),
      subtitle: Text('${(current['successful'] as List).length} succeeded · '
          '${(current['skipped'] as List).length} skipped · ${failed.length} failed'),
      children: [
        for (final row in NodeHost.map(current['results']).entries)
          ListTile(
              title: Text(names[row.key] ?? row.key),
              subtitle: Text(
                '${readableState((row.value as Map)['status'])}${(row.value as Map)['message'] == null ? '' : ' · ${(row.value as Map)['message']}'}',
              )),
      ],
    );
  }
}
