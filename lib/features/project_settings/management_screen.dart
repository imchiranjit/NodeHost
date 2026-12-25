import 'package:flutter/material.dart';

import '../../core/ui.dart';
import '../../platform.dart';

enum ManagementSection { recovery, health, boot }

class ManagementScreen extends StatefulWidget {
  const ManagementScreen(
      {super.key, required this.project, required this.section});
  final Map<String, dynamic> project;
  final ManagementSection section;

  @override
  State<ManagementScreen> createState() => _ManagementScreenState();
}

class _ManagementScreenState extends State<ManagementScreen> {
  final form = GlobalKey<FormState>();
  final values = <String, dynamic>{};
  String? error;
  bool busy = false;

  @override
  void initState() {
    super.initState();
    final project = widget.project;
    values.addAll(switch (widget.section) {
      ManagementSection.recovery => {
          'mode': 'NEVER',
          'maxRetries': 5,
          'initialDelayMs': 1000,
          'maximumDelayMs': 60000,
          'backoffMultiplier': 2.0,
          'failureWindowMs': 600000,
          'resetAfterHealthyMs': 300000,
          'jitter': false,
          ...NodeHost.map(project['restartPolicy'] ?? {}),
          'enabled': project['enabled'] ?? true,
          'restoreTunnelAfterRecovery':
              project['restoreTunnelAfterRecovery'] ?? false,
          'startupTimeoutMs': project['startupTimeoutMs'],
          'shutdownTimeoutMs': project['shutdownTimeoutMs'],
        },
      ManagementSection.health => {
          'enabled': false,
          'type': 'TCP',
          'path': '/health',
          'intervalSeconds': 30,
          'timeoutSeconds': 5,
          'startupGraceSeconds': 20,
          'failureThreshold': 3,
          'successThreshold': 1,
          'expectedStatusCodes': [200, 204],
          'restartOnFailure': false,
          ...NodeHost.map(project['healthCheck'] ?? {}),
        },
      ManagementSection.boot => {
          'autoStartOnBoot': project['autoStartOnBoot'] ?? false,
          'startupDelaySeconds': project['startupDelaySeconds'] ?? 15,
          'restoreTunnel': project['restoreTunnel'] ?? false,
        },
    });
  }

  Future<void> save() async {
    if (!form.currentState!.validate()) return;
    setState(() => busy = true);
    final settings = Map<String, dynamic>.from(values);
    final config = switch (widget.section) {
      ManagementSection.recovery => {
          'enabled': settings.remove('enabled'),
          'restoreTunnelAfterRecovery':
              settings.remove('restoreTunnelAfterRecovery'),
          'startupTimeoutMs': settings.remove('startupTimeoutMs'),
          'shutdownTimeoutMs': settings.remove('shutdownTimeoutMs'),
          'restartPolicy': settings,
        },
      ManagementSection.health => {'healthCheck': settings},
      ManagementSection.boot => settings,
    };
    try {
      await NodeHost.call(
          'server.configure', {'id': widget.project['id'], 'config': config});
      if (mounted) Navigator.pop(context);
    } catch (failure) {
      if (mounted)
        setState(() {
          busy = false;
          error = errorMessage(failure);
        });
    }
  }

  Widget toggle(String key, String label, [String? description]) =>
      SwitchListTile(
        contentPadding: EdgeInsets.zero,
        value: values[key] == true,
        onChanged: busy ? null : (value) => setState(() => values[key] = value),
        title: Text(label),
        subtitle: description == null ? null : Text(description),
      );

  Widget options(String key, String label, Map<String, String> choices) =>
      Padding(
        padding: const EdgeInsets.only(bottom: 12),
        child: DropdownButtonFormField<String>(
          isExpanded: true,
          initialValue: values[key] as String,
          decoration: InputDecoration(
              labelText: label, border: const OutlineInputBorder()),
          items: choices.entries
              .map((item) =>
                  DropdownMenuItem(value: item.key, child: Text(item.value)))
              .toList(),
          onChanged:
              busy ? null : (value) => setState(() => values[key] = value),
        ),
      );

  Widget number(String key, String label,
          {bool optional = false, bool decimal = false}) =>
      Padding(
        padding: const EdgeInsets.only(bottom: 12),
        child: TextFormField(
          initialValue: values[key]?.toString(),
          keyboardType: TextInputType.numberWithOptions(decimal: decimal),
          decoration: InputDecoration(
              labelText: label,
              helperText:
                  optional ? 'Leave blank to use the app default' : null,
              border: const OutlineInputBorder()),
          validator: (value) {
            if (optional && (value ?? '').isEmpty) return null;
            return (decimal
                        ? double.tryParse(value ?? '')
                        : int.tryParse(value ?? '')) ==
                    null
                ? 'Enter a number'
                : null;
          },
          onChanged: (value) => values[key] =
              decimal ? double.tryParse(value) : int.tryParse(value),
        ),
      );

  List<Widget> recovery() => [
        toggle('enabled', 'Project enabled',
            'Disabled projects cannot start or recover automatically.'),
        options('mode', 'Restart policy', {
          'NEVER': 'Never',
          'ON_FAILURE': 'On failure',
          'ALWAYS': 'Always',
          'UNLESS_STOPPED': 'Unless stopped',
        }),
        if (values['mode'] != 'NEVER') ...[
          number('maxRetries', 'Maximum attempts'),
          number('initialDelayMs', 'Initial delay (ms)'),
          number('maximumDelayMs', 'Maximum delay (ms)'),
          number('backoffMultiplier', 'Backoff multiplier', decimal: true),
          number('failureWindowMs', 'Failure window (ms)'),
          number(
              'resetAfterHealthyMs', 'Healthy interval to reset attempts (ms)'),
          toggle('jitter', 'Vary retry delays'),
        ],
        toggle(
            'restoreTunnelAfterRecovery',
            'Restore an active tunnel after recovery',
            'Allow this project to become publicly reachable again if its server crashes while a connector is active.'),
        const SectionTitle('Timeouts'),
        number('startupTimeoutMs', 'Startup timeout (ms)', optional: true),
        number('shutdownTimeoutMs', 'Graceful shutdown timeout (ms)',
            optional: true),
      ];

  List<Widget> health() => [
        toggle('enabled', 'Enable health checks'),
        options('type', 'Probe type',
            {'TCP': 'TCP', 'HTTP': 'HTTP', 'PROCESS_ONLY': 'Process only'}),
        const Padding(
            padding: EdgeInsets.only(bottom: 12),
            child: Text(
                'TCP and HTTP probe the local origin. A successful probe shows reachability.')),
        if (values['type'] == 'HTTP') ...[
          Padding(
              padding: const EdgeInsets.only(bottom: 12),
              child: TextFormField(
                initialValue: values['path'] as String?,
                onChanged: (value) => values['path'] = value,
                decoration: const InputDecoration(
                    labelText: 'Local path', border: OutlineInputBorder()),
              )),
          Padding(
              padding: const EdgeInsets.only(bottom: 12),
              child: TextFormField(
                initialValue:
                    (values['expectedStatusCodes'] as List).join(', '),
                decoration: const InputDecoration(
                    labelText: 'Expected HTTP status codes',
                    border: OutlineInputBorder()),
                validator: (value) => (value ?? '')
                        .split(',')
                        .any((item) => int.tryParse(item.trim()) == null)
                    ? 'Use comma-separated status codes'
                    : null,
                onChanged: (value) => values['expectedStatusCodes'] = value
                    .split(',')
                    .map((item) => int.tryParse(item.trim()))
                    .whereType<int>()
                    .toList(),
              )),
        ],
        number('intervalSeconds', 'Interval (seconds)'),
        number('timeoutSeconds', 'Probe timeout (seconds)'),
        number('startupGraceSeconds', 'Startup grace (seconds)'),
        number('failureThreshold', 'Failures before unhealthy'),
        number('successThreshold', 'Successes before healthy'),
        toggle('restartOnFailure', 'Stop an unhealthy server for recovery',
            'Automatic relaunch follows the project restart policy.'),
      ];

  List<Widget> boot() => [
        toggle('autoStartOnBoot', 'Restore this project on reboot',
            'Enable boot restoration in app settings to run opted-in projects after unlocking the device.'),
        number('startupDelaySeconds', 'Startup delay (seconds)'),
        toggle('restoreTunnel', 'Restore its tunnel on boot',
            'Allow public exposure after reboot when the project’s connector configuration is enabled.'),
      ];

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(
            title: Text(switch (widget.section) {
          ManagementSection.recovery => 'Recovery & timeouts',
          ManagementSection.health => 'Health configuration',
          ManagementSection.boot => 'Boot restoration',
        })),
        body: Form(
            key: form,
            child: PageList(children: [
              if (error != null) ErrorNotice(error!),
              ...switch (widget.section) {
                ManagementSection.recovery => recovery(),
                ManagementSection.health => health(),
                ManagementSection.boot => boot(),
              },
              FilledButton(
                  onPressed: busy ? null : save,
                  child: Text(busy ? 'Saving…' : 'Save settings')),
            ])),
      );
}
