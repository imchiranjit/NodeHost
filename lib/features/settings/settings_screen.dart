import 'dart:async';

import 'package:flutter/material.dart';

import '../../core/ui.dart';
import '../../platform.dart';
import '../source_control/git_api.dart';
import '../source_control/git_import.dart';

class SettingsScreen extends StatefulWidget {
  const SettingsScreen({super.key});

  @override
  State<SettingsScreen> createState() => _SettingsScreenState();
}

class _SettingsScreenState extends State<SettingsScreen> {
  final form = GlobalKey<FormState>();
  final fields = <String, TextEditingController>{};
  Map<String, dynamic>? settings, runtime, verification, restore;
  bool busy = false;
  String? error;
  Timer? poll;

  static const labels = {
    'maxServers': 'Concurrent servers',
    'maxInstallJobs': 'Concurrent installs',
    'maxTunnels': 'Concurrent tunnels',
    'startupTimeoutMs': 'Default startup timeout (ms)',
    'shutdownTimeoutMs': 'Default shutdown timeout (ms)',
    'logFiles': 'Retained log files per project',
    'logBytes': 'Maximum bytes per log file',
    'historyDays': 'History retention (days)',
  };

  @override
  void initState() {
    super.initState();
    refresh();
  }

  Future<void> refresh() async {
    try {
      final value = NodeHost.map(await NodeHost.call('settings.get'));
      final info = NodeHost.map(await NodeHost.call('runtime.info'));
      if (!mounted) return;
      setState(() {
        settings = value;
        runtime = info;
        for (final key in labels.keys) {
          fields.putIfAbsent(key, TextEditingController.new).text =
              '${value[key]}';
        }
        error = null;
      });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> run(Future<void> Function() operation) async {
    setState(() {
      busy = true;
      error = null;
    });
    try {
      await operation();
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> save() async {
    if (!form.currentState!.validate()) return;
    await run(() async {
      await NodeHost.call('settings.update', {
        for (final entry in fields.entries)
          entry.key: int.parse(entry.value.text.trim()),
        'wakeLock': settings?['wakeLock'],
        'bootRestoration': settings?['bootRestoration'],
      });
      await refresh();
      if (mounted)
        ScaffoldMessenger.of(context)
            .showSnackBar(const SnackBar(content: Text('Settings saved')));
    });
  }

  Future<void> verify(bool repair) => run(() async {
        final result = NodeHost.map(
            await NodeHost.call(repair ? 'runtime.repair' : 'runtime.verify'));
        if (mounted) setState(() => verification = result);
      });

  Future<void> restoreProjects() => run(() async {
        final result = NodeHost.map(await NodeHost.call('server.restoreBoot'));
        if (!mounted) return;
        setState(() => restore = result);
        poll?.cancel();
        poll = Timer.periodic(const Duration(seconds: 2), (timer) async {
          try {
            final latest = NodeHost.map(
                await NodeHost.call('job.get', {'jobId': result['jobId']}));
            if (mounted) setState(() => restore = latest);
            if (latest['finished'] == true) timer.cancel();
          } catch (failure) {
            timer.cancel();
            if (mounted) setState(() => error = errorMessage(failure));
          }
        });
      });

  @override
  void dispose() {
    poll?.cancel();
    for (final controller in fields.values) {
      controller.dispose();
    }
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('Settings')),
        body: Form(
            key: form,
            child: PageList(children: [
              if (error != null)
                ErrorNotice(error!, retry: settings == null ? refresh : null),
              if (busy || settings == null && error == null)
                const LinearProgressIndicator(semanticsLabel: 'Working'),
              if (settings != null) ...[
                const SectionTitle('Hosting limits & retention'),
                for (final item in labels.entries)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 12),
                    child: TextFormField(
                        controller: fields[item.key],
                        enabled: !busy,
                        keyboardType: TextInputType.number,
                        validator: (value) =>
                            int.tryParse(value?.trim() ?? '') == null
                                ? 'Enter a whole number'
                                : null,
                        decoration: InputDecoration(
                            labelText: item.value,
                            border: const OutlineInputBorder())),
                  ),
                const SectionTitle('Background hosting'),
                SwitchListTile(
                  value: settings?['wakeLock'] == true,
                  onChanged: busy
                      ? null
                      : (value) =>
                          setState(() => settings!['wakeLock'] = value),
                  title: const Text('Keep CPU awake while hosting'),
                  subtitle: const Text(
                      'A wake lock uses more battery while the screen is off.'),
                ),
                SwitchListTile(
                  value: settings?['bootRestoration'] == true,
                  onChanged: busy
                      ? null
                      : (value) =>
                          setState(() => settings!['bootRestoration'] = value),
                  title: const Text('Automatic boot restoration'),
                  subtitle: const Text(
                      'Starts opted-in projects after unlock when Android allows it. Configure tunnel restoration per project.'),
                ),
                FilledButton(
                    onPressed: busy ? null : save,
                    child: const Text('Save settings')),
                Wrap(spacing: 8, runSpacing: 8, children: [
                  TextButton(
                      onPressed: busy
                          ? null
                          : () => run(() async {
                                await NodeHost.call('settings.battery');
                              }),
                      child: const Text('Battery optimization settings')),
                  TextButton(
                      onPressed: busy
                          ? null
                          : () => run(() async {
                                await NodeHost.call('settings.notifications');
                              }),
                      child: const Text('Allow notifications')),
                  OutlinedButton(
                      onPressed: busy || restore?['finished'] == false
                          ? null
                          : restoreProjects,
                      child: const Text('Restore boot projects')),
                ]),
                if (restore case final job?) ...[
                  Text(
                      'Restored ${(job['successful'] as List).length} · ${(job['skipped'] as List).length} skipped · '
                      '${(job['failed'] as Map).length} failed · ${job['completed']} of ${job['total']} complete'),
                  for (final details in (job['failed'] as Map).values)
                    Text('$details'),
                ],
                const SectionTitle('Source control'),
                ListTile(
                  contentPadding: EdgeInsets.zero,
                  leading: const Icon(Icons.account_tree_outlined),
                  title: const Text('GitHub account'),
                  onTap: () => gitPage<void>(context, const GitHubScreen()),
                ),
                const SectionTitle('Runtime'),
                Text(
                    'Node.js ${runtime?['nodeVersion']} · npm ${runtime?['npmVersion']} · ${runtime?['abi']}'),
                Text(runtime?['available'] == true
                    ? 'Android runtime packaged'
                    : 'Android runtime unavailable'),
                Wrap(spacing: 8, children: [
                  OutlinedButton(
                      onPressed: busy ? null : () => verify(false),
                      child: const Text('Verify runtime')),
                  OutlinedButton(
                      onPressed: busy ? null : () => verify(true),
                      child: const Text('Repair npm bundle')),
                ]),
                if (verification case final result?)
                  if (result['ok'] == true)
                    const Text('Runtime checksums verified')
                  else
                    ErrorNotice(
                        'Verification found ${(result['failed'] as List).length} issue(s).\n'
                        '${(result['failed'] as List).take(4).join('\n')}'),
              ],
            ])),
      );
}
