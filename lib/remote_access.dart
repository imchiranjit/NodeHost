import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'platform.dart';

class RemoteAccessScreen extends StatefulWidget {
  const RemoteAccessScreen({
    super.key,
    required this.project,
    required this.openLogs,
  });

  final Map<String, dynamic> project;
  final VoidCallback openLogs;

  @override
  State<RemoteAccessScreen> createState() => _RemoteAccessScreenState();
}

class _RemoteAccessScreenState extends State<RemoteAccessScreen> {
  Map<String, dynamic> runtime = {};
  Map<String, dynamic> snapshot = {};
  bool serverReady = false;
  bool pending = false;
  bool refreshing = false;
  String? loadError;
  Timer? poll;

  String get id => widget.project['id'] as String;

  @override
  void initState() {
    super.initState();
    refresh();
    poll = Timer.periodic(const Duration(seconds: 2), (_) => refresh());
  }

  @override
  void dispose() {
    poll?.cancel();
    super.dispose();
  }

  Future<void> refresh() async {
    if (refreshing) return;
    refreshing = true;
    try {
      final info = NodeHost.map(await NodeHost.call('tunnel.runtimeInfo'));
      final tunnel =
          NodeHost.map(await NodeHost.call('tunnel.snapshot', {'id': id}));
      final projects = await NodeHost.projects();
      if (!mounted) return;
      setState(() {
        runtime = info;
        snapshot = tunnel;
        serverReady =
            projects.any((p) => p['id'] == id && p['state'] == 'RUNNING');
        loadError = null;
      });
    } catch (error) {
      if (mounted) setState(() => loadError = describeError(error));
    } finally {
      refreshing = false;
    }
  }

  String describeError(Object error) => error is PlatformException
      ? (error.message ?? error.code)
      : error.toString();

  Future<void> action(String method,
      [Map<String, dynamic> data = const {}]) async {
    if (pending || !mounted) return;
    setState(() => pending = true);
    try {
      await NodeHost.call('tunnel.$method', {'id': id, ...data});
      if (method == 'stop' || method == 'restart' || data['enabled'] == false) {
        if (mounted)
          setState(() {
            snapshot = {
              ...snapshot,
              'publicUrl': null,
              'publicVerified': false
            };
          });
      }
    } catch (error) {
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text(describeError(error))));
      }
    } finally {
      await refresh();
      if (mounted) setState(() => pending = false);
    }
  }

  Future<void> expose(String method, bool named, bool accessProtected) async {
    final approved = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('Expose this server remotely?'),
        content: Text(named && accessProtected
            ? 'Cloudflare will route traffic from the configured hostname to this server. Verify that the Cloudflare Access policy is active. The connector token authenticates the phone to Cloudflare.'
            : 'Anyone who can reach the public URL can send requests to this server unless you have configured visitor authentication. Continue only if the project is ready for public traffic.'),
        actions: [
          TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('Cancel')),
          FilledButton(
              onPressed: () => Navigator.pop(context, true),
              child: const Text('Expose server')),
        ],
      ),
    );
    if (approved == true) await action(method, {'confirmed': true});
  }

  Future<void> editNamed(Map<String, dynamic> config) async {
    final settings = await showDialog<Map<String, dynamic>>(
      context: context,
      builder: (_) => _NamedSettings(config: config),
    );
    if (settings != null) await action('configure', settings);
  }

  @override
  Widget build(BuildContext context) {
    final config = NodeHost.map(snapshot['config'] ?? {});
    final named = config['mode'] == 'named';
    final enabled = config['enabled'] == true;
    final accessProtected = config['accessProtected'] == true;
    final available = runtime['available'] == true;
    final phase = snapshot['phase'] as String? ?? 'STOPPED';
    final active =
        {'STARTING', 'CONNECTED', 'RECONNECTING', 'STOPPING'}.contains(phase);
    final url = snapshot['publicUrl'] as String?;
    final canStart =
        !pending && enabled && serverReady && available && phase != 'STOPPING';
    final status = switch (phase) {
      'STARTING' => 'Starting connector',
      'CONNECTED' => 'Connector connected',
      'RECONNECTING' => 'Reconnecting',
      'STOPPING' => 'Stopping connector',
      'FAILED' => 'Connector failed',
      _ => 'Stopped',
    };
    return Scaffold(
      appBar: AppBar(title: Text(widget.project['name'] as String)),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          Text('Remote Access',
              style: Theme.of(context).textTheme.headlineSmall),
          if (loadError != null) Text(loadError!),
          ListTile(
            contentPadding: EdgeInsets.zero,
            leading: Icon(
                available ? Icons.check_circle_outline : Icons.info_outline),
            title: Text(runtime.isEmpty
                ? 'Checking Cloudflare runtime'
                : available
                    ? 'Cloudflare runtime ${runtime['version']}'
                    : 'Cloudflare runtime unavailable'),
            subtitle: Text(serverReady
                ? 'Local server is ready'
                : 'Start the local server from the dashboard'),
          ),
          Card(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                SwitchListTile(
                  title: Text(
                      named ? 'Enable named tunnel' : 'Enable Quick Tunnel'),
                  value: enabled,
                  onChanged: pending || snapshot.isEmpty || phase == 'STOPPING'
                      ? null
                      : (value) => action('configure', {'enabled': value}),
                ),
                Padding(
                  padding: const EdgeInsets.fromLTRB(16, 0, 16, 16),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(status,
                          style: Theme.of(context).textTheme.titleMedium),
                      Text(
                          'Local origin · ${snapshot['localUrl'] ?? "http://127.0.0.1:${widget.project['port']}"}'),
                      if (active)
                        Text(
                            'Tunnel uptime · ${snapshot['uptimeSeconds'] ?? 0}s'),
                      if (snapshot['error'] != null)
                        Text('${snapshot['error']}',
                            style: TextStyle(
                                color: Theme.of(context).colorScheme.error)),
                      if (url != null) ...[
                        const SizedBox(height: 12),
                        Text(named
                            ? 'Configured hostname'
                            : 'Assigned public HTTPS URL'),
                        SelectableText(url),
                        Text(snapshot['publicVerified'] == true
                            ? 'Public HTTPS verified'
                            : accessProtected
                                ? 'Verify visitor access in your browser'
                                : 'Public HTTPS verification pending'),
                        Wrap(
                          children: [
                            IconButton(
                                tooltip: 'Copy public URL',
                                icon: const Icon(Icons.copy),
                                onPressed: pending
                                    ? null
                                    : () async {
                                        final live = NodeHost.map(
                                            await NodeHost.call(
                                                'tunnel.snapshot', {'id': id}));
                                        if (live['publicUrl'] == url)
                                          await Clipboard.setData(
                                              ClipboardData(text: url));
                                      }),
                            IconButton(
                                tooltip: 'Share public URL',
                                icon: const Icon(Icons.share),
                                onPressed:
                                    pending ? null : () => action('share')),
                            IconButton(
                                tooltip: 'Open public URL',
                                icon: const Icon(Icons.open_in_new),
                                onPressed:
                                    pending ? null : () => action('open')),
                          ],
                        ),
                      ],
                      const SizedBox(height: 12),
                      Wrap(
                        spacing: 8,
                        runSpacing: 4,
                        children: [
                          FilledButton(
                            onPressed: canStart && !active
                                ? () => expose('start', named, accessProtected)
                                : null,
                            child: const Text('Start tunnel'),
                          ),
                          OutlinedButton(
                            onPressed: !pending && active && phase != 'STOPPING'
                                ? () => action('stop')
                                : null,
                            child: const Text('Stop tunnel'),
                          ),
                          OutlinedButton(
                            onPressed: canStart && active
                                ? () =>
                                    expose('restart', named, accessProtected)
                                : null,
                            child: const Text('Restart tunnel'),
                          ),
                          TextButton(
                              onPressed: widget.openLogs,
                              child: const Text('Tunnel logs')),
                        ],
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
          TextButton(
            onPressed: pending || active || snapshot.isEmpty
                ? null
                : () => editNamed(config),
            child: Text(named
                ? 'Named tunnel settings and token rotation'
                : 'Configure a named tunnel'),
          ),
          if (named)
            TextButton(
              onPressed: pending || active ? null : () => switchToQuick(),
              child: const Text('Remove named tunnel and use Quick Tunnel'),
            ),
        ],
      ),
    );
  }

  Future<void> switchToQuick() async {
    final approved = await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
              title: const Text('Remove named tunnel configuration?'),
              content: const Text(
                  'NodeHost will delete the stored connector token and hostname.'),
              actions: [
                TextButton(
                    onPressed: () => Navigator.pop(context),
                    child: const Text('Cancel')),
                FilledButton(
                    onPressed: () => Navigator.pop(context, true),
                    child: const Text('Remove')),
              ],
            ));
    if (approved == true) await action('remove');
  }
}

class _NamedSettings extends StatefulWidget {
  const _NamedSettings({required this.config});
  final Map<String, dynamic> config;

  @override
  State<_NamedSettings> createState() => _NamedSettingsState();
}

class _NamedSettingsState extends State<_NamedSettings> {
  late final hostname =
      TextEditingController(text: widget.config['hostname'] as String?);
  final token = TextEditingController();
  late bool accessProtected = widget.config['accessProtected'] == true;
  final form = GlobalKey<FormState>();

  @override
  void dispose() {
    hostname.dispose();
    token.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
        title: const Text('Named tunnel'),
        content: Form(
          key: form,
          child: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                const Text(
                    'Create a tunnel and published application route in the Cloudflare dashboard. Set the service URL to the local origin shown on this screen.'),
                TextFormField(
                  controller: hostname,
                  keyboardType: TextInputType.url,
                  decoration:
                      const InputDecoration(labelText: 'Public hostname'),
                  validator: (text) =>
                      text == null || text.trim().isEmpty ? 'Required' : null,
                ),
                TextFormField(
                  controller: token,
                  obscureText: true,
                  autocorrect: false,
                  enableSuggestions: false,
                  decoration: InputDecoration(
                    labelText: widget.config['hasToken'] == true
                        ? 'Replacement connector token'
                        : 'Connector token',
                  ),
                  validator: (text) => widget.config['hasToken'] != true &&
                          (text == null || text.trim().isEmpty)
                      ? 'Required'
                      : null,
                ),
                CheckboxListTile(
                  contentPadding: EdgeInsets.zero,
                  title: const Text(
                      'Cloudflare Access is configured in the dashboard'),
                  value: accessProtected,
                  onChanged: (value) =>
                      setState(() => accessProtected = value == true),
                ),
              ],
            ),
          ),
        ),
        actions: [
          TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('Cancel')),
          FilledButton(
            onPressed: () {
              if (form.currentState?.validate() != true) return;
              Navigator.pop(context, {
                'mode': 'named',
                'enabled': widget.config['mode'] == 'named' &&
                    widget.config['enabled'] == true,
                'hostname': hostname.text,
                'accessProtected': accessProtected,
                if (token.text.trim().isNotEmpty) 'token': token.text,
              });
            },
            child: const Text('Save'),
          ),
        ],
      );
}
