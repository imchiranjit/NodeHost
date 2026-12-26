part of 'package_manager_screen.dart';

Future<void> _change(
  BuildContext context,
  PackageApi api,
  String method, {
  List<PackageSelection> selected = const [],
  PackageData? detail,
  String? initialVersion,
  String? summary,
  PackageData extra = const {},
}) async {
  PackageData? project;
  PackageData settings = {};
  try {
    project = (await NodeHost.projects())
        .where((row) => row['id'] == api.projectId)
        .firstOrNull;
    if (const {'install', 'installAll', 'cleanInstall', 'update', 'dedupe'}
        .contains(method)) {
      settings = await api.data('registry.list');
    }
  } catch (failure) {
    if (context.mounted)
      ScaffoldMessenger.of(context)
          .showSnackBar(SnackBar(content: Text(errorMessage(failure))));
    return;
  }
  if (!context.mounted || project == null) return;
  final state = project['state'];
  final running = !const {'STOPPED', 'FAILED', null}.contains(state);
  final names = detail == null
      ? selected.map((item) => item.name).join(', ')
      : detail['name'] as String;
  final title = switch (method) {
    'install' => 'Install $names',
    'uninstall' => 'Remove dependencies',
    'update' => 'Update within declared ranges',
    'installAll' => 'Install all dependencies',
    'cleanInstall' => 'Clean reinstall',
    'dedupe' => 'Deduplicate dependencies',
    'recover' => 'Restore manifests',
    _ => readableState(method),
  };
  final job = await showDialog<PackageJob>(
    context: context,
    barrierDismissible: false,
    builder: (context) => _ChangeDialog(
        api: api,
        method: method,
        title: title,
        selected: selected,
        detail: detail,
        initialVersion: initialVersion,
        summary: summary,
        extra: extra,
        activeServer: running,
        trusted: settings['trustedScripts'] == true),
  );
  if (context.mounted && job != null)
    await _open(context, _JobScreen(api: api, job: job));
}

class _ChangeDialog extends StatefulWidget {
  const _ChangeDialog(
      {required this.api,
      required this.method,
      required this.title,
      required this.selected,
      required this.detail,
      required this.initialVersion,
      required this.summary,
      required this.extra,
      required this.activeServer,
      required this.trusted});
  final PackageApi api;
  final String method, title;
  final List<PackageSelection> selected;
  final PackageData? detail;
  final String? initialVersion, summary;
  final PackageData extra;
  final bool activeServer, trusted;

  @override
  State<_ChangeDialog> createState() => _ChangeState();
}

class _ChangeState extends State<_ChangeDialog> {
  late final version =
      TextEditingController(text: widget.initialVersion ?? 'latest');
  late DependencyCategory category = DependencyCategory.values.firstWhere(
      (value) =>
          value.name.toUpperCase() ==
          _rows(widget.detail?['declared']).firstOrNull?['category'],
      orElse: () => DependencyCategory.production);
  late PackageSave save = widget.initialVersion == null
      ? PackageSave.defaultRange
      : PackageSave.exact;
  PackageNetwork network = PackageNetwork.online;
  bool stop = false,
      restart = false,
      scripts = false,
      accept = false,
      busy = false;
  String? error;
  PackageData? reviewed;
  String? reviewedSpec;
  bool get installing => widget.method == 'install';
  bool get permitsScripts => const {
        'install',
        'installAll',
        'cleanInstall',
        'update',
        'dedupe'
      }.contains(widget.method);

  @override
  void dispose() {
    version.dispose();
    super.dispose();
  }

  Future<void> pickVersion() async {
    final data = widget.detail!;
    final same = data['installed'] as String?;
    final tags = _map(data['tags']).keys;
    final versions = _strings(data['versions']);
    final choice = await showDialog<String>(
        context: context,
        builder: (context) {
          final items = <String>{
            'latest',
            if (same != null) same,
            ...tags,
            ...versions
          }.toList();
          return AlertDialog(
              title: const Text('Select a version'),
              content: SizedBox(
                width: 420,
                height: 420,
                child: _PackageList(
                    length: items.length,
                    item: (context, index) {
                      final item = items[index];
                      final label = item == same
                          ? 'Installed version'
                          : tags.contains(item)
                              ? 'Distribution tag'
                              : item.contains('-')
                                  ? 'Prerelease'
                                  : null;
                      return ListTile(
                          title: Text(item),
                          subtitle: label == null ? null : Text(label),
                          onTap: () => Navigator.pop(context, item));
                    }),
              ),
              actions: [
                TextButton(
                    onPressed: () => Navigator.pop(context),
                    child: const Text('Cancel'))
              ]);
        });
    if (mounted && choice != null)
      setState(() {
        version.text = choice;
        accept = false;
      });
  }

  Future<void> submit() async {
    final versionText =
        version.text.trim().isEmpty ? 'latest' : version.text.trim();
    setState(() {
      busy = true;
      error = null;
    });
    try {
      if (installing &&
          network == PackageNetwork.online &&
          reviewedSpec != versionText) {
        final data = await widget.api.data('compatibility',
            {'name': widget.detail!['name'], 'version': versionText});
        if (!mounted) return;
        setState(() {
          reviewed = data;
          reviewedSpec = versionText;
          accept = false;
        });
        // Give the user a separate chance to review the resolved version and manifest change.
        return;
      }
      final chosen = installing
          ? [
              PackageSelection(widget.detail!['name'] as String,
                  version: versionText, category: category, save: save)
            ]
          : widget.selected;
      final job = await widget.api.begin(widget.method,
          selection: chosen,
          network: network,
          stop: stop,
          restart: restart,
          scripts: scripts,
          acceptWarnings: accept,
          extra: widget.extra);
      if (mounted) Navigator.pop(context, job);
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final detail = widget.detail;
    final spec = version.text.trim().isEmpty ? 'latest' : version.text.trim();
    final warnings = _strings(reviewed?['warnings'] ?? detail?['warnings'])
        .where((warning) =>
            warning != 'METADATA_COMPATIBLE' && warning != 'UNKNOWN')
        .toList();
    final needsReview =
        installing && network == PackageNetwork.online && reviewedSpec != spec;
    final needsConsent = installing &&
        !needsReview &&
        (warnings.isNotEmpty || network != PackageNetwork.online);
    final resolved = reviewed?['version'] as String?;
    final intended = resolved == null
        ? spec
        : switch (save) {
            PackageSave.exact => resolved,
            PackageSave.tilde => '~$resolved',
            PackageSave.caret => '^$resolved',
            PackageSave.defaultRange =>
              spec.startsWith('^') || spec.startsWith('~')
                  ? spec
                  : '^$resolved',
          };
    final section = switch (category) {
      DependencyCategory.production => 'dependencies',
      DependencyCategory.development => 'devDependencies',
      DependencyCategory.optional => 'optionalDependencies',
      DependencyCategory.peer => 'peerDependencies',
    };
    return AlertDialog(
      title: Text(widget.title),
      scrollable: true,
      content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            if (widget.summary != null) SelectableText(widget.summary!),
            if (widget.method == 'uninstall')
              const Text(
                  'Removing a direct dependency can break imports and application code.'),
            if (widget.method == 'cleanInstall')
              const Text(
                  'npm ci rebuilds node_modules from the existing lockfile.'),
            if (widget.method == 'recover')
              const Text(
                  'Restore package.json and the lockfiles from this recovery copy. Reinstall dependencies afterwards to reconcile node_modules.'),
            if (installing) ...[
              TextField(
                controller: version,
                enabled: !busy,
                decoration: InputDecoration(
                    labelText: 'Version, range or distribution tag',
                    suffixIcon: IconButton(
                        onPressed: busy ? null : pickVersion,
                        tooltip: 'Choose a published version',
                        icon: const Icon(Icons.list))),
                onChanged: (_) => setState(() => accept = false),
              ),
              DropdownButtonFormField<DependencyCategory>(
                  initialValue: category,
                  isExpanded: true,
                  decoration:
                      const InputDecoration(labelText: 'Dependency category'),
                  items: DependencyCategory.values
                      .map((value) => DropdownMenuItem(
                          value: value, child: Text(readableState(value.name))))
                      .toList(),
                  onChanged: busy
                      ? null
                      : (value) => setState(() => category = value!)),
              DropdownButtonFormField<PackageSave>(
                  initialValue: save,
                  isExpanded: true,
                  decoration: const InputDecoration(labelText: 'Save strategy'),
                  items: PackageSave.values
                      .map((value) => DropdownMenuItem(
                          value: value,
                          child: Text(value == PackageSave.defaultRange
                              ? 'npm default'
                              : readableState(value.name))))
                      .toList(),
                  onChanged:
                      busy ? null : (value) => setState(() => save = value!)),
              const SizedBox(height: 12),
              Text(
                  'Proposed package.json entry\n$section · ${detail!['name']} · $intended'),
              if (resolved != null) Text('Resolved version $resolved'),
              if (warnings.isNotEmpty)
                Padding(
                    padding: const EdgeInsets.only(top: 8),
                    child: Text(warnings.map(readableState).join(' · '))),
              const Text('Metadata checks are advisory for Android ARM64.'),
            ],
            if (widget.method != 'recover')
              DropdownButtonFormField<PackageNetwork>(
                  initialValue: network,
                  isExpanded: true,
                  decoration: const InputDecoration(labelText: 'Network mode'),
                  items: PackageNetwork.values
                      .map((value) => DropdownMenuItem(
                          value: value, child: Text(value.label)))
                      .toList(),
                  onChanged: busy
                      ? null
                      : (value) => setState(() {
                            network = value!;
                            if (network == PackageNetwork.offline)
                              scripts = false;
                            accept = false;
                          })),
            if (needsConsent)
              CheckboxListTile(
                  contentPadding: EdgeInsets.zero,
                  title: Text(network == PackageNetwork.online
                      ? 'Accept these compatibility warnings'
                      : 'Continue using available cached metadata and artifacts'),
                  value: accept,
                  onChanged: busy
                      ? null
                      : (value) => setState(() => accept = value == true)),
            if (permitsScripts)
              CheckboxListTile(
                  contentPadding: EdgeInsets.zero,
                  value: scripts,
                  title: const Text('Run lifecycle scripts'),
                  subtitle: Text(widget.trusted
                      ? 'Scripts run arbitrary code under the shared NodeHost Android UID.'
                      : 'Enable project-level trust in Registry settings.'),
                  onChanged: !widget.trusted ||
                          busy ||
                          network == PackageNetwork.offline
                      ? null
                      : (value) => setState(() => scripts = value == true)),
            if (widget.activeServer) ...[
              CheckboxListTile(
                  contentPadding: EdgeInsets.zero,
                  value: stop,
                  title: const Text('Stop the server and its tunnel'),
                  onChanged: busy
                      ? null
                      : (value) => setState(() {
                            stop = value == true;
                            if (!stop) restart = false;
                          })),
              if (widget.method != 'recover')
                CheckboxListTile(
                    contentPadding: EdgeInsets.zero,
                    value: restart,
                    title: const Text('Restart the server after verification'),
                    onChanged: !stop || busy
                        ? null
                        : (value) => setState(() => restart = value == true)),
            ],
            if (error != null) ErrorNotice(error!),
            if (busy)
              const LinearProgressIndicator(
                  semanticsLabel: 'Validating package operation'),
          ]),
      actions: [
        TextButton(
            onPressed: busy ? null : () => Navigator.pop(context),
            child: const Text('Cancel')),
        FilledButton(
            onPressed:
                busy || widget.activeServer && !stop || needsConsent && !accept
                    ? null
                    : submit,
            child: Text(needsReview
                ? 'Review version'
                : widget.activeServer
                    ? 'Stop and continue'
                    : 'Confirm operation')),
      ],
    );
  }
}

class _JobScreen extends StatefulWidget {
  const _JobScreen({required this.api, required this.job});
  final PackageApi api;
  final PackageJob job;
  @override
  State<_JobScreen> createState() => _JobState();
}

class _JobState extends State<_JobScreen> {
  late PackageJob job = widget.job;
  Timer? timer;
  String? error;
  bool refreshing = false;

  @override
  void initState() {
    super.initState();
    refresh();
    if (job.active)
      timer = Timer.periodic(const Duration(seconds: 1), (_) => refresh());
  }

  @override
  void dispose() {
    timer?.cancel();
    super.dispose();
  }

  Future<void> refresh() async {
    if (refreshing) return;
    refreshing = true;
    try {
      final result = await widget.api.data('historyDetails', {'jobId': job.id});
      if (!mounted) return;
      setState(() {
        job = PackageJob(result);
        error = null;
      });
      if (!job.active) timer?.cancel();
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      refreshing = false;
    }
  }

  Future<void> cancel() async {
    try {
      await widget.api.call('job.cancel', {'jobId': job.id});
      await refresh();
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  @override
  Widget build(BuildContext context) {
    final row = job.data;
    final logs = row['logs'] as String?;
    return Scaffold(
      appBar: AppBar(title: Text(readableState(job.operation)), actions: [
        IconButton(
            onPressed: refresh,
            tooltip: 'Refresh operation',
            icon: const Icon(Icons.refresh)),
      ]),
      body: PageList(children: [
        Semantics(
            liveRegion: true,
            child: Text(readableState(job.state),
                style: Theme.of(context).textTheme.headlineSmall)),
        if (job.active)
          const LinearProgressIndicator(
              semanticsLabel: 'Package operation active'),
        if (error != null) ErrorNotice(error!, retry: refresh),
        if (row['message'] case final String message)
          job.state == 'COMPLETED' ? Text(message) : ErrorNotice(message),
        if (job.active)
          Align(
              alignment: Alignment.centerLeft,
              child: OutlinedButton(
                  onPressed: job.state == 'CANCELLING' ? null : cancel,
                  child: const Text('Cancel operation'))),
        if (row['startedAt'] case final int started)
          _fact('Started',
              DateTime.fromMillisecondsSinceEpoch(started).toLocal()),
        if (row['durationMs'] case final int duration)
          _fact('Duration', '${(duration / 1000).toStringAsFixed(1)} s'),
        _fact('npm exit status', row['exitCode']),
        _fact('Failure code', row['errorCode']),
        if (_rows(row['packages']).isNotEmpty)
          _fact(
              'Packages',
              _rows(row['packages'])
                  .map((pkg) =>
                      '${pkg['name']}${pkg['version'] == null ? '' : '@${pkg['version']}'}')
                  .join(', ')),
        if (_strings(row['changedPaths']).isNotEmpty)
          _fact('Changed manifests', _strings(row['changedPaths']).join(', ')),
        if (row['fingerprintBefore'] != null)
          _fact('Previous fingerprint', row['fingerprintBefore']),
        if (row['fingerprintAfter'] != null)
          _fact('Verified fingerprint', row['fingerprintAfter']),
        if (!job.active &&
            row['recoveryAvailable'] == true &&
            job.state != 'COMPLETED') ...[
          Wrap(spacing: 8, runSpacing: 8, children: [
            OutlinedButton(
                onPressed: () => _change(context, widget.api, 'recover',
                    extra: {'confirmed': true, 'recoveryId': job.id}),
                child: const Text('Review manifest recovery')),
            OutlinedButton(
                onPressed: () => _change(context, widget.api, 'cleanInstall'),
                child: const Text('Clean reinstall')),
          ]),
        ],
        const SectionTitle('npm logs'),
        if (logs == null || logs.isEmpty)
          const Text('No retained npm lines for this operation.')
        else
          SelectableText(logs, style: const TextStyle(fontFamily: 'monospace')),
      ]),
    );
  }
}

class _HistoryScreen extends StatefulWidget {
  const _HistoryScreen({required this.api});
  final PackageApi api;
  @override
  State<_HistoryScreen> createState() => _HistoryState();
}

class _HistoryState extends State<_HistoryScreen> {
  List<PackageJob>? jobs;
  String operation = 'ALL';
  String? error;

  @override
  void initState() {
    super.initState();
    refresh();
  }

  Future<void> refresh() async {
    try {
      final rows =
          (await widget.api.list('history')).map(PackageJob.new).toList();
      if (mounted)
        setState(() {
          jobs = rows;
          error = null;
        });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  @override
  Widget build(BuildContext context) {
    final rows = (jobs ?? [])
        .where((job) => operation == 'ALL' || job.operation == operation)
        .toList();
    return Scaffold(
      appBar: AppBar(title: const Text('Operation history'), actions: [
        IconButton(
            onPressed: refresh,
            tooltip: 'Refresh operation history',
            icon: const Icon(Icons.refresh)),
      ]),
      body: Column(children: [
        if (error != null) ErrorNotice(error!, retry: refresh),
        DropdownButton<String>(
            value: operation,
            items: {
              'ALL',
              operation,
              ...(jobs ?? []).map((job) => job.operation)
            }
                .map((value) => DropdownMenuItem(
                    value: value,
                    child: Text(value == 'ALL'
                        ? 'All operation types'
                        : readableState(value))))
                .toList(),
            onChanged: (value) => setState(() => operation = value!)),
        Expanded(
            child: jobs == null && error == null
                ? _loading('Loading operation history')
                : rows.isEmpty
                    ? const Center(child: Text('No operations found.'))
                    : _PackageList(
                        length: rows.length,
                        item: (context, index) {
                          final job = rows[index];
                          final started = DateTime.fromMillisecondsSinceEpoch(
                                  job.data['startedAt'] as int)
                              .toLocal();
                          return ListTile(
                              title: Text(readableState(job.operation)),
                              subtitle: Text(
                                  '${readableState(job.state)} · ${MaterialLocalizations.of(context).formatMediumDate(started)}'),
                              trailing: const Icon(Icons.chevron_right),
                              onTap: () async {
                                await _open(context,
                                    _JobScreen(api: widget.api, job: job));
                                if (mounted) refresh();
                              });
                        })),
      ]),
    );
  }
}
