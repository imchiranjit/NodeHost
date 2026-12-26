import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../core/ui.dart';
import '../../platform.dart';
import '../terminal/terminal_screen.dart';
import '../code_editor/editor_screen.dart';
import 'package_api.dart';

part 'package_discovery.dart';
part 'package_inventory.dart';
part 'package_settings.dart';
part 'package_jobs.dart';

Future<T?> _open<T>(BuildContext context, Widget page) =>
    Navigator.of(context).push<T>(MaterialPageRoute(builder: (_) => page));

class PackageManagerScreen extends StatefulWidget {
  const PackageManagerScreen({super.key, required this.project});
  final PackageData project;

  @override
  State<PackageManagerScreen> createState() => _PackageManagerState();
}

class _PackageManagerState extends State<PackageManagerScreen> {
  late final api = PackageApi(widget.project['id'] as String);
  StreamSubscription<PackageData>? events;
  PackageData? installed, audit;
  List<PackageJob> jobs = [];
  int? outdated;
  String? error;

  @override
  void initState() {
    super.initState();
    refresh();
    events = api.events.listen((event) {
      final type = event['type'];
      if (type == 'package.dependenciesChanged' ||
          type == 'package.manifestChanged') {
        outdated = null;
      }
      if (type == 'snapshot.required' ||
          type == 'package.manifestChanged' ||
          type == 'package.dependenciesChanged' ||
          type == 'package.auditCompleted' ||
          type == 'package.registryChanged' ||
          type == 'package.jobStarted' ||
          type == 'package.jobFinished' ||
          type == 'package.jobFailed') {
        refresh();
      }
    }, onError: (_) {});
  }

  @override
  void dispose() {
    events?.cancel();
    super.dispose();
  }

  Future<void> refresh() async {
    try {
      final status = await api.data('audit.status');
      final active =
          (await api.list('job.active')).map(PackageJob.new).toList();
      if (!mounted) return;
      setState(() {
        audit = status;
        jobs = active;
        error = null;
      });
      if (active.any((job) => job.active)) return;
      final inventory = await api.data('listInstalled');
      if (mounted) setState(() => installed = inventory);
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> section(Widget screen) async {
    await _open(context, screen);
    if (mounted) await refresh();
  }

  @override
  Widget build(BuildContext context) {
    final inventory = installed;
    final workspace = inventory?['workspaces'] == true;
    return Scaffold(
      appBar: AppBar(title: const Text('Package manager'), actions: [
        PopupMenuButton<String>(
          tooltip: 'npm terminal actions',
          onSelected: (value) async {
            if (value == 'shell') {
              await openTerminal(context,
                  project: widget.project, type: 'PROJECT_SHELL');
            } else if (value == 'run') {
              await chooseTerminalNpm(context, widget.project);
            } else {
              await openTerminal(context,
                  project: widget.project,
                  type: 'NPM_COMMAND',
                  arguments: [value]);
            }
            if (mounted) await refresh();
          },
          itemBuilder: (_) => [
            const PopupMenuItem(
                value: 'shell', child: Text('Open project shell')),
            const PopupMenuItem(value: 'run', child: Text('Run npm script')),
            const PopupMenuItem(value: 'ls', child: Text('Run npm ls')),
            if (!workspace) ...[
              const PopupMenuItem(
                  value: 'install', child: Text('Run npm install in terminal')),
              const PopupMenuItem(
                  value: 'ci', child: Text('Run npm ci in terminal')),
            ],
          ],
          icon: const Icon(Icons.terminal),
        ),
        IconButton(
            onPressed: refresh,
            tooltip: 'Refresh package manager',
            icon: const Icon(Icons.refresh)),
      ]),
      body: PageList(onRefresh: refresh, children: [
        Text('${widget.project['name']}',
            style: Theme.of(context).textTheme.headlineSmall),
        if (error != null) ErrorNotice(error!, retry: refresh),
        if (workspace)
          const ListTile(
              leading: Icon(Icons.account_tree_outlined),
              title: Text('Workspace project'),
              subtitle: Text(
                  'Package changes are unavailable for workspace projects.')),
        if (inventory != null)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 12),
            child: Wrap(spacing: 12, runSpacing: 8, children: [
              Chip(label: Text('${inventory['directCount']} direct')),
              Chip(label: Text('${inventory['installedCount']} installed')),
              Chip(label: Text('${inventory['missingCount']} missing')),
              if (outdated != null) Chip(label: Text('$outdated outdated')),
            ]),
          ),
        FilledButton.icon(
            onPressed: () => section(_DiscoverScreen(api: api)),
            icon: const Icon(Icons.search),
            label: const Text('Discover packages')),
        if (jobs.isNotEmpty) const SectionTitle('Active operations'),
        ...jobs.map((job) => ListTile(
              leading: const SizedBox.square(
                  dimension: 24, child: CircularProgressIndicator()),
              title: Text(readableState(job.operation)),
              subtitle: Text(readableState(job.state)),
              onTap: () => section(_JobScreen(api: api, job: job)),
            )),
        const SectionTitle('Project dependencies'),
        _section(
            Icons.description_outlined,
            'Open package.json',
            'View or edit the project manifest',
            SourceEditorScreen(
                project: widget.project, initialPath: 'package.json')),
        _section(Icons.inventory_2_outlined, 'Installed packages',
            'Declarations and installed modules', _InstalledScreen(api: api)),
        ListTile(
            leading: const Icon(Icons.system_update_alt),
            title: const Text('Updates'),
            subtitle:
                const Text('Compare installed, wanted and latest versions'),
            trailing: const Icon(Icons.chevron_right),
            onTap: () async {
              final count = await _open<int>(context, _UpdatesScreen(api: api));
              if (mounted && count != null) setState(() => outdated = count);
              if (mounted) await refresh();
            }),
        _section(
            Icons.account_tree_outlined,
            'Dependency tree',
            'Explore nested dependencies and why they exist',
            _TreeScreen(api: api)),
        _section(Icons.security_outlined, 'Security audit',
            _auditLabel(audit?['status']), _AuditScreen(api: api)),
        Wrap(spacing: 8, runSpacing: 8, children: [
          OutlinedButton(
              onPressed:
                  workspace ? null : () => _change(context, api, 'installAll'),
              child: const Text('Install all')),
          OutlinedButton(
              onPressed: workspace
                  ? null
                  : () => _change(context, api, 'cleanInstall'),
              child: const Text('Clean reinstall')),
          OutlinedButton(
              onPressed:
                  workspace ? null : () => _change(context, api, 'dedupe'),
              child: const Text('Deduplicate')),
        ]),
        const SectionTitle('Package management'),
        _section(Icons.history, 'Operation history',
            'Results, logs and manifest recovery', _HistoryScreen(api: api)),
        _section(Icons.storage_outlined, 'Cache',
            'Storage, verification and cleanup', _CacheScreen(api: api)),
        _section(
            Icons.dns_outlined,
            'Registry settings',
            'HTTPS registry routes and project credentials',
            _RegistryScreen(api: api)),
      ]),
    );
  }

  Widget _section(
          IconData icon, String title, String description, Widget screen) =>
      ListTile(
          leading: Icon(icon),
          title: Text(title),
          subtitle: Text(description),
          trailing: const Icon(Icons.chevron_right),
          onTap: () => section(screen));
}

class _PackageList extends StatelessWidget {
  const _PackageList(
      {required this.length, required this.item, this.controller});
  final int length;
  final IndexedWidgetBuilder item;
  final ScrollController? controller;

  @override
  Widget build(BuildContext context) => Center(
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 780),
          child: ListView.builder(
              controller: controller,
              padding: const EdgeInsets.fromLTRB(12, 4, 12, 24),
              itemCount: length,
              itemBuilder: item),
        ),
      );
}

Widget _field(BuildContext context,
        {required String label,
        required ValueChanged<String> onChanged,
        TextEditingController? controller,
        String? initialValue}) =>
    Padding(
      padding: const EdgeInsets.fromLTRB(16, 8, 16, 8),
      child: TextFormField(
        controller: controller,
        initialValue: initialValue,
        onChanged: onChanged,
        decoration: InputDecoration(
            labelText: label, prefixIcon: const Icon(Icons.search)),
      ),
    );

Widget _loading(String label) =>
    Center(child: CircularProgressIndicator(semanticsLabel: label));

String _auditLabel(Object? value) => switch (value) {
      'CLEAR' => 'No vulnerabilities reported',
      'VULNERABLE' => 'Vulnerabilities reported',
      'UNAVAILABLE' => 'Audit service unavailable',
      'PRIVATE_UNSUPPORTED' => 'Registry does not support audit',
      _ => 'Audit not performed',
    };

List<String> _strings(dynamic data) =>
    (data as List? ?? []).whereType<String>().toList();
List<PackageData> _rows(dynamic data) =>
    data == null ? [] : NodeHost.maps(data);
PackageData _map(dynamic data) => data == null ? {} : NodeHost.map(data);
