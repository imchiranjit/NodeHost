import 'package:flutter/material.dart';

import 'terminal_api.dart';

class TerminalSettings extends StatefulWidget {
  const TerminalSettings(this.settings, {super.key});
  final TerminalRow settings;

  @override
  State<TerminalSettings> createState() => _TerminalSettingsState();
}

class _TerminalSettingsState extends State<TerminalSettings> {
  late final values = TerminalRow.of(widget.settings);
  final changes = <String, dynamic>{};
  bool saving = false;

  void update(String key, dynamic value) => setState(() {
        values[key] = value;
        changes[key] = value;
      });

  Widget toggle(String key, String label, {String? description}) =>
      SwitchListTile(
        title: Text(label),
        subtitle: description == null ? null : Text(description),
        value: values[key] == true,
        onChanged: (value) => update(key, value),
      );

  Widget choice(String key, String label, Map<String, String> options) =>
      ListTile(
        title: Text(label),
        trailing: DropdownButton<String>(
          value: values[key] as String?,
          onChanged: (value) => update(key, value),
          items: [
            for (final option in options.entries)
              DropdownMenuItem(value: option.key, child: Text(option.value)),
          ],
        ),
      );

  Widget number(String key, String label, int low, int high, int step) {
    final value = ((values[key] as int?) ?? low).clamp(low, high);
    return ListTile(
      title: Text('$label · $value'),
      subtitle: Slider(
        value: value.toDouble(),
        min: low.toDouble(),
        max: high.toDouble(),
        divisions: (high - low) ~/ step,
        onChanged: (next) => update(key, next.round()),
      ),
    );
  }

  Future<void> save() async {
    setState(() => saving = true);
    try {
      final result = await TerminalApi.call('settings.update', changes);
      if (mounted) Navigator.pop(context, result);
    } catch (error) {
      if (!mounted) return;
      setState(() => saving = false);
      ScaffoldMessenger.of(context)
          .showSnackBar(SnackBar(content: Text(error.toString())));
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('Terminal settings'), actions: [
          TextButton(
              onPressed: saving ? null : save, child: const Text('Save')),
        ]),
        body: SafeArea(
          child: Align(
            alignment: Alignment.topCenter,
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 720),
              child: ListView(children: [
                choice('theme', 'Color theme',
                    {'system': 'System', 'dark': 'Dark', 'light': 'Light'}),
                choice('fontFamily', 'Font family', {
                  'monospace': 'Monospace',
                  'sans-serif-monospace': 'Android monospace',
                }),
                number('fontSize', 'Font size', 9, 28, 1),
                number('lineHeight', 'Line height %', 100, 170, 5),
                choice('cursorStyle', 'Cursor style',
                    {'block': 'Block', 'bar': 'Bar', 'underline': 'Underline'}),
                toggle('cursorBlink', 'Blink cursor'),
                toggle('toolbar', 'Show keyboard toolbar'),
                toggle('copyOnSelection', 'Copy selected text automatically'),
                toggle('confirmPaste', 'Confirm multiline paste'),
                const Divider(),
                choice('defaultType', 'Default session', {
                  'GENERAL_SHELL': 'General shell',
                  'PROJECT_SHELL': 'Project shell',
                  'NODE_REPL': 'Node REPL',
                }),
                const ListTile(
                    title: Text('Default shell'),
                    subtitle: Text('/system/bin/sh')),
                number('maxSessions', 'Concurrent sessions', 1, 6, 1),
                number('scrollbackLines', 'Scrollback lines', 200, 6000, 200),
                number('outputKiB', 'New session output limit (KiB)', 64, 2048,
                    64),
                toggle('persistOutput', 'Save transcripts after exit',
                    description:
                        'New sessions can save output containing sensitive information on this device.'),
                toggle('restoreLast', 'Reopen last viewed session'),
                toggle('keepInBackground',
                    'Keep terminals in the foreground service',
                    description:
                        'Shows a notification with terminal controls while Android permits the service to run.'),
                const Divider(),
                choice('historyMode', 'Saved commands', {
                  'off': 'Off',
                  'session': 'Per session',
                  'project': 'Per project',
                }),
                const ListTile(
                    subtitle: Text(
                        'Save only the commands you enter in the history dialog. Commands may contain secrets.')),
                number('historyLimit', 'Saved commands per scope', 10, 100, 10),
              ]),
            ),
          ),
        ),
      );
}
