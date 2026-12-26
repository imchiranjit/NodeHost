import 'package:flutter/material.dart';

import '../../core/ui.dart';
import '../../platform.dart';
import 'monitoring_data.dart';

class MonitoringSettings extends StatefulWidget {
  const MonitoringSettings({super.key, this.projectId, this.policy = false});

  final String? projectId;
  final bool policy;

  @override
  State<MonitoringSettings> createState() => _MonitoringSettingsState();
}

class _MonitoringSettingsState extends State<MonitoringSettings> {
  final form = GlobalKey<FormState>();
  final controllers = <String, TextEditingController>{};
  MonitoringMap? values;
  String? error;
  bool busy = false;

  MonitoringMap get projectArgs => {
        if (widget.projectId != null) 'projectId': widget.projectId,
      };

  @override
  void initState() {
    super.initState();
    load();
  }

  Future<void> load() => run(() async {
        final data = asMap(await monitor(
            widget.policy ? 'policy.get' : 'status', projectArgs));
        if (!mounted) return;
        for (final entry in controllers.entries) {
          entry.value.text = data[entry.key]?.toString() ?? '';
        }
        setState(() => values = data);
      });

  Future<void> run(Future<void> Function() task) async {
    if (busy) return;
    setState(() {
      error = null;
      busy = true;
    });
    try {
      await task();
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  @override
  void dispose() {
    for (final controller in controllers.values) {
      controller.dispose();
    }
    super.dispose();
  }

  Widget toggle(String key, String label, [String? help]) => SwitchListTile(
        contentPadding: EdgeInsets.zero,
        title: Text(label),
        subtitle: help == null ? null : Text(help),
        value: values?[key] == true,
        onChanged:
            busy ? null : (value) => setState(() => values![key] = value),
      );

  Widget field(String key, String label, int minimum, int maximum,
      {bool optional = false}) {
    final controller = controllers.putIfAbsent(
        key, () => TextEditingController(text: values?[key]?.toString() ?? ''));
    return Padding(
      padding: const EdgeInsets.only(bottom: 14),
      child: TextFormField(
        controller: controller,
        keyboardType: TextInputType.number,
        decoration: InputDecoration(
            labelText: label, border: const OutlineInputBorder()),
        validator: (text) {
          if (optional && (text?.trim().isEmpty ?? true)) return null;
          final value = int.tryParse(text?.trim() ?? '');
          return value != null && value >= minimum && value <= maximum
              ? null
              : 'Enter a whole number from $minimum to $maximum.';
        },
      ),
    );
  }

  Widget choice(String key, String label, Map<String, String> items) => Padding(
        padding: const EdgeInsets.only(bottom: 14),
        child: DropdownButtonFormField<String>(
          key: ValueKey('$key:${values?[key]}'),
          initialValue:
              items.containsKey(values?[key]) ? values![key] as String : null,
          isExpanded: true,
          decoration: InputDecoration(
              labelText: label, border: const OutlineInputBorder()),
          items: items.entries
              .map((entry) =>
                  DropdownMenuItem(value: entry.key, child: Text(entry.value)))
              .toList(),
          onChanged:
              busy ? null : (value) => setState(() => values![key] = value),
        ),
      );

  Future<void> save() async {
    if (form.currentState?.validate() != true) return;
    final args = {
      ...values!,
      ...projectArgs,
      for (final entry in controllers.entries)
        entry.key: int.tryParse(entry.value.text.trim()),
    };
    final automatic = [
      args['onExcessiveCpu'],
      args['onExcessiveMemory'],
    ].any((action) => action == 'STOP_SERVER' || action == 'RESTART_SERVER');
    if (widget.policy && args['enabled'] == true && automatic) {
      final confirmed = await confirmAction(
          context,
          'Enable automatic action',
          'NodeHost may stop or restart this server when a measured threshold is sustained. A restart interrupts active requests and can close its tunnel.',
          'Enable policy');
      if (!confirmed || !mounted) return;
    }
    await run(() async {
      await monitor(widget.policy ? 'policy.update' : 'configure', args);
      if (!widget.policy && args['notifications'] == true) {
        await NodeHost.call('settings.notifications');
      }
      if (mounted) Navigator.pop(context, true);
    });
  }

  Future<void> reset() => run(() async {
        await monitor(widget.policy ? 'policy.remove' : 'configure', {
          ...projectArgs,
          if (!widget.policy) 'reset': true,
        });
        if (mounted) Navigator.pop(context, true);
      });

  Future<void> clearHistory() async {
    final confirmed = await confirmAction(
        context,
        'Clear metric history',
        'Delete historical resource measurements from NodeHost?',
        'Clear history');
    if (!confirmed || !mounted) return;
    await run(() async {
      await monitor('clearHistory', {'confirmed': true});
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
            const SnackBar(content: Text('Monitoring history cleared')));
      }
    });
  }

  @override
  Widget build(BuildContext context) {
    const normalization = {
      'SINGLE_CORE': 'Relative to one core',
      'TOTAL_CAPACITY': 'Relative to total logical capacity',
    };
    final actions = {
      'DISABLED': 'Disabled',
      'NOTIFY': 'Notify',
      if (widget.projectId != null) ...{
        'STOP_SERVER': 'Stop server',
        'RESTART_SERVER': 'Restart server',
      },
    };
    return Scaffold(
      appBar: AppBar(
          title: Text(widget.policy
              ? widget.projectId == null
                  ? 'Default resource policy'
                  : 'Project resource policy'
              : 'Monitoring settings')),
      body: Form(
        key: form,
        child: PageList(children: [
          if (error != null)
            ErrorNotice(error!, retry: values == null ? load : null),
          if (busy) const LinearProgressIndicator(),
          if (values != null) ...[
            if (widget.policy) ...[
              if (widget.projectId != null)
                toggle('enabled', 'Enable resource policy',
                    'New and existing projects begin with resource limits disabled.'),
              choice('cpuNormalization', 'CPU threshold basis', normalization),
              field('cpuWarningPercent', 'CPU warning threshold (%)', 1,
                  values?['cpuNormalization'] == 'TOTAL_CAPACITY' ? 100 : 6400),
              field('rssWarningMiB', 'RSS warning threshold (MiB)', 16, 32768),
              field('sustainedThresholdSeconds',
                  'Sustained threshold (seconds)', 3, 1800),
              field(
                  'consecutiveSamples', 'Consecutive measured samples', 2, 30),
              field('warningCooldownSeconds', 'Warning cooldown (seconds)', 30,
                  86400),
              choice('onExcessiveCpu', 'High CPU action', actions),
              choice('onExcessiveMemory', 'High RSS action', actions),
              if (widget.projectId != null) ...[
                field('maximumRestarts', 'Automatic restarts per 30 minutes', 1,
                    3),
                const SectionTitle('V8 old-generation heap'),
                const Text(
                    'Applies on the next start. RSS also includes native memory and external allocations. Leave blank to use the Node.js default.'),
                const SizedBox(height: 12),
                field('nodeHeapLimitMiB', 'V8 heap limit (MiB)', 16, 8192,
                    optional: true),
              ],
            ] else ...[
              choice('mode', 'Sampling mode', const {
                'DISABLED': 'Disabled',
                'LOW_POWER': 'Low power',
                'BALANCED': 'Balanced',
                'HIGH_REFRESH': 'High refresh',
              }),
              field('foregroundSeconds',
                  'Balanced interval on screen (seconds)', 1, 30),
              field('backgroundSeconds', 'Background interval (seconds)', 15,
                  300),
              choice('cpuNormalization', 'Displayed CPU basis', normalization),
              toggle('telemetry', 'Cooperative Node.js telemetry',
                  'Enable V8 heap and event loop readings on the next compatible Node.js launch.'),
              toggle('history', 'Persist monitoring history'),
              field('retentionDays', 'Long-range retention (days)', 1, 7),
              field('maximumRows', 'Maximum retained metric rows', 3000, 90000),
              field('storageScanMinutes', 'Storage result freshness (minutes)',
                  10, 1440),
              toggle('notifications', 'Android resource notifications'),
              ListTile(
                contentPadding: EdgeInsets.zero,
                leading: const Icon(Icons.rule),
                title: const Text('Default resource policy'),
                subtitle: const Text('Threshold defaults for project policies'),
                onTap: () => Navigator.push(
                    context,
                    MaterialPageRoute(
                        builder: (_) =>
                            const MonitoringSettings(policy: true))),
              ),
            ],
            const SizedBox(height: 12),
            Wrap(spacing: 12, runSpacing: 8, children: [
              FilledButton(
                  onPressed: busy ? null : save, child: const Text('Save')),
              OutlinedButton(
                  onPressed: busy ? null : reset,
                  child: const Text('Reset to defaults')),
              if (!widget.policy)
                TextButton(
                    onPressed: busy ? null : clearHistory,
                    child: const Text('Clear metric history')),
            ]),
          ],
        ]),
      ),
    );
  }
}
