part of 'package_manager_screen.dart';

class _RegistryScreen extends StatefulWidget {
  const _RegistryScreen({required this.api});
  final PackageApi api;
  @override
  State<_RegistryScreen> createState() => _RegistryState();
}

class _RegistryState extends State<_RegistryScreen> {
  PackageData? data;
  String? error, message;
  bool busy = false;

  @override
  void initState() {
    super.initState();
    refresh();
  }

  Future<void> refresh() async {
    try {
      final result = await widget.api.data('registry.list');
      if (mounted)
        setState(() {
          data = result;
          error = null;
        });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> act(String method, PackageData args) async {
    if (busy) return;
    setState(() {
      busy = true;
      error = null;
      message = null;
    });
    try {
      final result = await widget.api.data('registry.$method', args);
      if (!mounted) return;
      if (method == 'test')
        setState(() => message = 'Registry responded over HTTPS.');
      else if (method == 'revealCredential') {
        await showDialog<void>(
            context: context,
            builder: (context) => AlertDialog(
                  title: const Text('Registry token'),
                  content:
                      SelectableText('${result['token'] ?? 'No token saved'}'),
                  actions: [
                    TextButton(
                        onPressed: () => Navigator.pop(context),
                        child: const Text('Close'))
                  ],
                ));
      } else {
        setState(() => data = result);
      }
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> configure([PackageData? route]) async {
    final args = await showDialog<PackageData>(
        context: context, builder: (_) => _RegistryEdit(route: route));
    if (mounted && args != null) await act('configure', args);
  }

  Future<void> token(String scope) async {
    final value = await showDialog<String>(
        context: context, builder: (_) => const _TokenDialog());
    if (mounted && value != null && value.isNotEmpty)
      await act('setCredential', {'scope': scope, 'token': value});
  }

  Future<void> lifecycle(bool value) async {
    if (value &&
        !await confirmAction(
            context,
            'Trust lifecycle scripts',
            'Dependency scripts execute arbitrary code. Imported projects and their dependencies share the NodeHost Android UID and can access its private files. '
                'Enable this permission only for projects and dependencies you trust. Each operation still requires an explicit opt-in.',
            'Trust this project')) return;
    if (mounted) await act('lifecycle', {'trusted': value, 'confirmed': true});
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('Registry settings')),
        body: data == null && error == null
            ? _loading('Loading registry settings')
            : PageList(children: [
                if (error != null) ErrorNotice(error!, retry: refresh),
                if (message != null)
                  Semantics(liveRegion: true, child: Text(message!)),
                if (busy)
                  const LinearProgressIndicator(
                      semanticsLabel: 'Updating registry settings'),
                if (data?['importedConfig'] == 'BLOCKED')
                  const ErrorNotice(
                      'The imported .npmrc contains active settings. Remove those entries in Files and recreate trusted routes here.'),
                if (data?['importedConfig'] == 'COMMENTS_ONLY')
                  const Text('The imported .npmrc contains comments only.'),
                FilledButton.tonalIcon(
                    onPressed: busy ? null : () => configure(),
                    icon: const Icon(Icons.add),
                    label: const Text('Configure registry')),
                const SectionTitle('Effective registries'),
                for (final route in _rows(data?['registries'])) ...[
                  ListTile(
                      title: Text((route['scope'] as String).isEmpty
                          ? 'Default registry'
                          : '${route['scope']}'),
                      subtitle: Text(
                          '${route['url']}\n${readableState(route['source'])}${route['token'] == null ? '' : ' · Token ${route['token']}'}'),
                      trailing: IconButton(
                          onPressed: busy ? null : () => configure(route),
                          tooltip: 'Edit registry',
                          icon: const Icon(Icons.edit_outlined))),
                  Wrap(spacing: 6, runSpacing: 6, children: [
                    TextButton(
                        onPressed: busy
                            ? null
                            : () => act('test', {'scope': route['scope']}),
                        child: const Text('Test connection')),
                    if (route['url'] != 'https://registry.npmjs.org/')
                      TextButton(
                          onPressed: busy
                              ? null
                              : () => token(route['scope'] as String),
                          child: Text(route['token'] == null
                              ? 'Set token'
                              : 'Replace token')),
                    if (route['token'] != null) ...[
                      TextButton(
                          onPressed: busy
                              ? null
                              : () async {
                                  if (await confirmAction(
                                          context,
                                          'Reveal registry token',
                                          'The token will be visible on this screen.',
                                          'Reveal') &&
                                      context.mounted) {
                                    await act('revealCredential', {
                                      'scope': route['scope'],
                                      'confirmed': true
                                    });
                                  }
                                },
                          child: const Text('Reveal token')),
                      TextButton(
                          onPressed: busy
                              ? null
                              : () async {
                                  if (await confirmAction(
                                          context,
                                          'Remove registry token',
                                          'This project may lose access to private packages.',
                                          'Remove') &&
                                      context.mounted) {
                                    await act('removeCredential',
                                        {'scope': route['scope']});
                                  }
                                },
                          child: const Text('Remove token')),
                    ],
                    if (route['source'] == 'PROJECT' ||
                        route['url'] != 'https://registry.npmjs.org/' ||
                        route['scope'] != '')
                      TextButton(
                          onPressed: busy
                              ? null
                              : () => act('remove', {
                                    'scope': route['scope'],
                                    'applicationDefault':
                                        route['source'] == 'APPLICATION'
                                  }),
                          child: Text(route['source'] == 'PROJECT'
                              ? 'Reset project override'
                              : 'Reset application route')),
                  ]),
                ],
                const SectionTitle('Lifecycle scripts'),
                SwitchListTile(
                    title: const Text('Trust this project'),
                    subtitle: const Text(
                        'Allow explicit script opt-in for individual operations.'),
                    value: data?['trustedScripts'] == true,
                    onChanged: busy || data == null ? null : lifecycle),
              ]),
      );
}

class _RegistryEdit extends StatefulWidget {
  const _RegistryEdit({this.route});
  final PackageData? route;
  @override
  State<_RegistryEdit> createState() => _RegistryEditState();
}

class _RegistryEditState extends State<_RegistryEdit> {
  late final scope =
      TextEditingController(text: widget.route?['scope'] as String?);
  late final url = TextEditingController(text: widget.route?['url'] as String?);
  bool application = false;
  @override
  void dispose() {
    scope.dispose();
    url.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
        title: const Text('Configure registry'),
        scrollable: true,
        content: Column(mainAxisSize: MainAxisSize.min, children: [
          TextField(
              controller: scope,
              decoration: const InputDecoration(
                  labelText: 'Scope (optional)', hintText: '@example')),
          TextField(
              controller: url,
              keyboardType: TextInputType.url,
              decoration:
                  const InputDecoration(labelText: 'HTTPS registry URL')),
          CheckboxListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('Application default'),
              subtitle: const Text('Apply to projects without an override.'),
              value: application,
              onChanged: (value) =>
                  setState(() => application = value == true)),
        ]),
        actions: [
          TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('Cancel')),
          FilledButton(
              onPressed: () => Navigator.pop(context, {
                    'scope': scope.text.trim(),
                    'url': url.text.trim(),
                    'applicationDefault': application
                  }),
              child: const Text('Save registry')),
        ],
      );
}

class _TokenDialog extends StatefulWidget {
  const _TokenDialog();
  @override
  State<_TokenDialog> createState() => _TokenState();
}

class _TokenState extends State<_TokenDialog> {
  final token = TextEditingController();
  @override
  void dispose() {
    token.clear();
    token.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
        title: const Text('Store project registry token'),
        content: TextField(
            controller: token,
            obscureText: true,
            enableSuggestions: false,
            autocorrect: false,
            decoration: const InputDecoration(labelText: 'Bearer token')),
        actions: [
          TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('Cancel')),
          FilledButton(
              onPressed: () => Navigator.pop(context, token.text.trim()),
              child: const Text('Save token')),
        ],
      );
}

class _CacheScreen extends StatefulWidget {
  const _CacheScreen({required this.api});
  final PackageApi api;
  @override
  State<_CacheScreen> createState() => _CacheState();
}

class _CacheState extends State<_CacheScreen> {
  PackageData? data;
  String? error;
  bool busy = false;
  @override
  void initState() {
    super.initState();
    refresh();
  }

  Future<void> refresh() async {
    try {
      final result = await widget.api.data('cache.info');
      if (mounted)
        setState(() {
          data = result;
          error = null;
        });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> job(bool clear) async {
    if (clear &&
        !await confirmAction(
            context,
            'Clear npm cache',
            'Remove cached packages and metadata for this project. Subsequent offline installs may need to download packages first.',
            'Clear cache')) return;
    if (!mounted) return;
    setState(() => busy = true);
    try {
      final result = await widget.api.begin(
          clear ? 'cache.clear' : 'cache.verify',
          extra: {'confirmed': clear});
      if (mounted)
        await _open(context, _JobScreen(api: widget.api, job: result));
      if (mounted) await refresh();
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('npm cache')),
        body: data == null && error == null
            ? _loading('Measuring cache storage')
            : PageList(children: [
                if (error != null) ErrorNotice(error!, retry: refresh),
                _fact('Location', data?['location']),
                if (data?['estimatedBytes'] case final int bytes)
                  _fact(
                      data?['estimateLimited'] == true
                          ? 'Estimated lower bound'
                          : 'Estimated size',
                      '${(bytes / 1048576).toStringAsFixed(2)} MiB'),
                _fact('Status', readableState(data?['status'])),
                if (data?['lastVerifiedAt'] case final int time)
                  _fact('Last verified',
                      DateTime.fromMillisecondsSinceEpoch(time).toLocal())
                else
                  const Text('Cache verification has not run.'),
                const Text(
                    'Offline availability depends on the lockfile and cached artifacts required by the install.'),
                Wrap(spacing: 8, runSpacing: 8, children: [
                  FilledButton.tonal(
                      onPressed: busy ? null : () => job(false),
                      child: const Text('Verify cache')),
                  OutlinedButton(
                      onPressed: busy ? null : () => job(true),
                      child: const Text('Clear cache')),
                ]),
              ]),
      );
}

class _AuditScreen extends StatefulWidget {
  const _AuditScreen({required this.api});
  final PackageApi api;
  @override
  State<_AuditScreen> createState() => _AuditState();
}

class _AuditState extends State<_AuditScreen> {
  PackageData? report;
  String? error;
  bool busy = false;
  @override
  void initState() {
    super.initState();
    refresh();
  }

  Future<void> refresh() async {
    try {
      final result = await widget.api.data('audit.status');
      if (mounted)
        setState(() {
          report = result;
          error = null;
        });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> audit() async {
    setState(() => busy = true);
    try {
      final settings = await widget.api.data('registry.list');
      final defaultRoute = _rows(settings['registries'])
          .firstWhere((route) => route['scope'] == '');
      final endpoint = defaultRoute['url'] as String;
      if (!mounted) return;
      if (!await confirmAction(
          context,
          'Send dependency information',
          'npm audit will send dependency names and versions, including private dependency information, to $endpoint. '
              'Run the audit only if you approve this service for the project.',
          'Run audit')) return;
      final result = await widget.api.begin('audit',
          extra: {'confirmed': true, 'auditRegistry': endpoint});
      if (mounted)
        await _open(context, _JobScreen(api: widget.api, job: result));
      if (mounted) await refresh();
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('Security audit')),
        body: report == null && error == null
            ? _loading('Loading latest audit')
            : PageList(children: [
                if (error != null) ErrorNotice(error!, retry: refresh),
                Text(_auditLabel(report?['status']),
                    style: Theme.of(context).textTheme.titleLarge),
                if (report?['message'] case final String message) Text(message),
                if (report?['checkedAt'] case final int time)
                  _fact('Checked',
                      DateTime.fromMillisecondsSinceEpoch(time).toLocal()),
                FilledButton.tonalIcon(
                    onPressed: busy ? null : audit,
                    icon: const Icon(Icons.security),
                    label: const Text('Run audit')),
                if (_map(report?['counts']).isNotEmpty)
                  Wrap(
                      spacing: 8,
                      runSpacing: 6,
                      children: _map(report?['counts'])
                          .entries
                          .map((entry) => Chip(
                              label: Text(
                                  '${readableState(entry.key)} ${entry.value}')))
                          .toList()),
                if (report?['truncated'] == true)
                  const Text('Showing the first 300 findings.'),
                for (final row in _rows(report?['findings']))
                  ExpansionTile(
                    title: Text(
                        '${row['name']} · ${readableState(row['severity'])}'),
                    subtitle: Text(
                        '${row['direct'] == true ? 'Direct' : 'Transitive'} · Affected ${row['range'] ?? 'range unavailable'}'
                        '${row['installed'] == null ? '' : ' · Installed ${row['installed']}'}'),
                    children: [
                      for (final advisory in _rows(row['advisories']))
                        ListTile(
                            title: Text('${advisory['title']}'),
                            subtitle: Text('${advisory['range'] ?? ''}'),
                            onTap: advisory['url'] is String
                                ? () => _external(context, widget.api,
                                    advisory['url'] as String)
                                : null),
                      if (row['remediation'] is Map) ...[
                        ListTile(
                            title: Text(
                                'Suggested update · ${row['remediation']['name']}@${row['remediation']['version']}'),
                            subtitle: Text(row['remediation']['major'] == true
                                ? 'May include a breaking change'
                                : 'Review the selected version')),
                        TextButton(
                            onPressed: () => _open(
                                context,
                                _DetailsScreen(
                                    api: widget.api,
                                    name: row['remediation']['name'] as String,
                                    version: row['remediation']['version']
                                        as String)),
                            child: const Text('Review remediation')),
                      ] else if (row['remediation'] == true)
                        TextButton(
                            onPressed: () =>
                                _open(context, _UpdatesScreen(api: widget.api)),
                            child: const Text('Review updates')),
                    ],
                  ),
              ]),
      );
}
