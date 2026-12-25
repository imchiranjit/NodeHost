import 'dart:convert';

import 'package:flutter/material.dart';

import '../../core/ui.dart';
import '../../platform.dart';

class EnvironmentScreen extends StatefulWidget {
  const EnvironmentScreen({super.key, required this.id});
  final String id;

  @override
  State<EnvironmentScreen> createState() => _EnvironmentScreenState();
}

class _EnvironmentScreenState extends State<EnvironmentScreen> {
  List<Map<String, dynamic>>? profiles;
  String? profile, error;
  bool busy = false;

  @override
  void initState() {
    super.initState();
    refresh();
  }

  Future<void> refresh() async {
    try {
      final rows = NodeHost.maps(
          await NodeHost.call('environment.listProfiles', {'id': widget.id}));
      if (!mounted) return;
      setState(() {
        profiles = rows;
        if (!rows.any((row) => row['id'] == profile)) {
          profile =
              rows.firstWhere((row) => row['active'] == true)['id'] as String;
        }
        error = null;
      });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<dynamic> call(String command,
          [Map<String, dynamic> args = const {}]) =>
      NodeHost.call('environment.$command',
          {'id': widget.id, 'profileId': profile, ...args});

  Future<void> mutate(String command,
      [Map<String, dynamic> args = const {}]) async {
    if (busy) return;
    setState(() => busy = true);
    try {
      await call(command, args);
      await refresh();
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> editProfile({Map<String, dynamic>? row}) async {
    final name = await editText(context,
        row == null ? 'Create profile' : 'Rename profile', 'Profile name',
        initial: row?['name'] as String?);
    if (name != null && mounted) {
      await mutate(
          row == null ? 'createProfile' : 'updateProfile', {'name': name});
    }
  }

  Future<void> editVariable([Map<String, dynamic>? item]) async {
    final value = await showDialog<Map<String, dynamic>>(
      context: context,
      builder: (_) => _VariableDialog(item: item),
    );
    if (value != null && mounted) await mutate('setVariable', value);
  }

  Future<void> reveal(String name) async {
    try {
      final value =
          await call('revealVariable', {'name': name, 'confirmed': true})
              as String;
      if (!mounted) return;
      await showDialog<void>(
        context: context,
        builder: (context) => AlertDialog(
          title: Text(name),
          content: SingleChildScrollView(child: Text(value)),
          actions: [
            TextButton(
                onPressed: () => Navigator.pop(context),
                child: const Text('Close')),
            FilledButton(
              onPressed: () async {
                Navigator.pop(context);
                await mutate('copyVariable', {'name': name, 'confirmed': true});
              },
              child: const Text('Copy secret'),
            ),
          ],
        ),
      );
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> importEnv() async {
    try {
      final uri = await NodeHost.call('environment.pickFile');
      if (uri != null && mounted)
        await mutate('import', {'uri': uri, 'secret': true});
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> exportEnv() async {
    try {
      final variables = await call('export');
      final text = const JsonEncoder.withIndent('  ').convert(variables);
      final uri = await NodeHost.call(
          'text.exportDestination', {'name': 'nodehost-environment.json'});
      if (uri != null) {
        await NodeHost.call('text.write', {'uri': uri, 'text': text});
        if (mounted)
          ScaffoldMessenger.of(context).showSnackBar(const SnackBar(
              content: Text('Profile exported without secrets')));
      }
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  @override
  Widget build(BuildContext context) {
    final row = profiles?.where((row) => row['id'] == profile).firstOrNull;
    final variables = NodeHost.maps(row?['variables'] ?? []);
    return Scaffold(
      appBar: AppBar(title: const Text('Environment')),
      body: PageList(onRefresh: refresh, children: [
        if (error != null) ErrorNotice(error!, retry: refresh),
        if (row == null && error == null)
          const LinearProgressIndicator(
              semanticsLabel: 'Loading environment profiles'),
        if (row != null) ...[
          DropdownButtonFormField<String>(
            key: ValueKey(profile),
            initialValue: profile,
            isExpanded: true,
            decoration: const InputDecoration(
                labelText: 'Profile', border: OutlineInputBorder()),
            items: profiles!
                .map((p) => DropdownMenuItem(
                      value: p['id'] as String,
                      child: Text(
                          '${p['name']}${p['active'] == true ? ' (active)' : ''}'),
                    ))
                .toList(),
            onChanged: busy ? null : (value) => setState(() => profile = value),
          ),
          Wrap(spacing: 8, children: [
            TextButton(
                onPressed: busy ? null : () => editProfile(),
                child: const Text('New profile')),
            TextButton(
                onPressed: busy ? null : () => editProfile(row: row),
                child: const Text('Rename')),
            if (row['active'] != true) ...[
              FilledButton.tonal(
                  onPressed: busy ? null : () => mutate('setActiveProfile'),
                  child: const Text('Make active')),
              TextButton(
                  onPressed: busy
                      ? null
                      : () async {
                          if (await confirmAction(
                              context,
                              'Delete profile?',
                              'Variables in this profile will be removed.',
                              'Delete')) {
                            if (mounted) await mutate('deleteProfile');
                          }
                        },
                  child: const Text('Delete profile')),
            ],
          ]),
          const Text(
              'The active profile applies on the next server start. Secrets are encrypted and hidden until you reveal them.'),
          const SectionTitle('Variables'),
          Wrap(spacing: 8, children: [
            FilledButton.icon(
                onPressed: busy ? null : () => editVariable(),
                icon: const Icon(Icons.add),
                label: const Text('Add variable')),
            TextButton(
                onPressed: busy ? null : importEnv,
                child: const Text('Import .env')),
            TextButton(
                onPressed: busy ? null : exportEnv,
                child: const Text('Export public values')),
          ]),
          if (variables.isEmpty)
            const Padding(
                padding: EdgeInsets.all(12),
                child: Text('This profile has no variables.')),
          for (final item in variables)
            ListTile(
              title: Text('${item['name']}'),
              subtitle: Text(
                  item['secret'] == true ? '••••••••' : '${item['value']}'),
              onTap: busy ? null : () => editVariable(item),
              trailing: PopupMenuButton<String>(
                tooltip: 'Actions for ${item['name']}',
                enabled: !busy,
                itemBuilder: (_) => [
                  if (item['secret'] == true)
                    const PopupMenuItem(
                        value: 'reveal', child: Text('Reveal secret')),
                  const PopupMenuItem(value: 'edit', child: Text('Edit value')),
                  const PopupMenuItem(
                      value: 'delete', child: Text('Delete variable')),
                ],
                onSelected: (action) async {
                  final name = item['name'] as String;
                  if (action == 'reveal') await reveal(name);
                  if (action == 'edit') await editVariable(item);
                  if (action == 'delete' &&
                      await confirmAction(
                          context,
                          'Delete $name?',
                          'The variable will be removed from this profile.',
                          'Delete')) {
                    if (mounted) await mutate('deleteVariable', {'name': name});
                  }
                },
              ),
            ),
        ],
      ]),
    );
  }
}

Future<String?> editText(BuildContext context, String title, String label,
    {String? initial}) async {
  var value = initial ?? '';
  return showDialog<String>(
    context: context,
    builder: (context) => AlertDialog(
      title: Text(title),
      content: TextFormField(
          initialValue: initial,
          decoration: InputDecoration(labelText: label),
          onChanged: (text) => value = text),
      actions: [
        TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('Cancel')),
        FilledButton(
            onPressed: () => Navigator.pop(context, value),
            child: const Text('Save')),
      ],
    ),
  );
}

class _VariableDialog extends StatefulWidget {
  const _VariableDialog({this.item});
  final Map<String, dynamic>? item;

  @override
  State<_VariableDialog> createState() => _VariableDialogState();
}

class _VariableDialogState extends State<_VariableDialog> {
  final form = GlobalKey<FormState>();
  late String name, value;
  late bool secret;

  @override
  void initState() {
    super.initState();
    name = widget.item?['name'] as String? ?? '';
    value = widget.item?['value'] as String? ?? '';
    secret = widget.item == null || widget.item?['secret'] == true;
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
        title: Text(widget.item == null ? 'Add variable' : 'Edit variable'),
        content: Form(
            key: form,
            child: SingleChildScrollView(
                child: Column(mainAxisSize: MainAxisSize.min, children: [
              TextFormField(
                  initialValue: name,
                  readOnly: widget.item != null,
                  decoration: const InputDecoration(labelText: 'Key'),
                  onChanged: (text) => name = text,
                  validator: (text) =>
                      RegExp(r'^[A-Za-z_][A-Za-z0-9_]*$').hasMatch(text ?? '')
                          ? null
                          : 'Enter a valid key'),
              TextFormField(
                  initialValue: value,
                  obscureText: secret,
                  enableSuggestions: !secret,
                  autocorrect: !secret,
                  decoration: InputDecoration(
                      labelText: widget.item?['secret'] == true
                          ? 'Replacement value'
                          : 'Value'),
                  onChanged: (text) => value = text),
              SwitchListTile(
                  contentPadding: EdgeInsets.zero,
                  value: secret,
                  onChanged: (value) => setState(() => secret = value),
                  title: const Text('Store as secret')),
            ]))),
        actions: [
          TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('Cancel')),
          FilledButton(
            onPressed: () {
              if (form.currentState!.validate())
                Navigator.pop(
                    context, {'name': name, 'value': value, 'secret': secret});
            },
            child: const Text('Save variable'),
          ),
        ],
      );
}
