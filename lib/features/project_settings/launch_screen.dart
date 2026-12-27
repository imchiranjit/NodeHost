import 'package:flutter/material.dart';

import '../../core/ui.dart';

class LaunchScreen extends StatefulWidget {
  const LaunchScreen(
      {super.key,
      required this.project,
      this.importing = false,
      this.installInitially = true});
  final Map<String, dynamic> project;
  final bool importing, installInitially;

  @override
  State<LaunchScreen> createState() => _LaunchScreenState();
}

class _LaunchScreenState extends State<LaunchScreen> {
  final form = GlobalKey<FormState>();
  final fields = <String, TextEditingController>{};
  late String host, mode;
  late bool trustScripts;
  bool trusted = false;
  late bool install = widget.installInitially;

  @override
  void initState() {
    super.initState();
    final project = widget.project;
    final entries = project['entries'] as List? ?? [];
    final values = {
      'name': project['name'] ?? '',
      'port': project['port'] ?? 3000,
      'entryPath': project['entryPath'] ?? entries.firstOrNull ?? '',
      'workingDirectory': project['workingDirectory'] ?? '.',
      'scriptName': project['scriptName'] ?? 'start',
      'nodeArguments': (project['nodeArguments'] as List? ?? []).join('\n'),
      'scriptArguments': (project['scriptArguments'] as List? ?? []).join('\n'),
    };
    values.forEach(
        (key, value) => fields[key] = TextEditingController(text: '$value'));
    host = project['host'] as String? ?? '127.0.0.1';
    mode = project['launchMode'] as String? ?? 'NODE_ENTRY';
    trustScripts = project['trustedNpmScripts'] == true;
  }

  @override
  void dispose() {
    for (final controller in fields.values) {
      controller.dispose();
    }
    super.dispose();
  }

  String value(String key) => fields[key]!.text;
  List<String> arguments(String key) =>
      value(key).isEmpty ? [] : value(key).split('\n');

  void save() {
    if (!form.currentState!.validate()) return;
    Navigator.pop(context, <String, dynamic>{
      'name': value('name').trim(),
      'port': int.parse(value('port').trim()),
      'host': host,
      'launchMode': mode,
      'entryPath': value('entryPath').trim(),
      'entryPoint': value('entryPath').trim(),
      'workingDirectory': value('workingDirectory').trim(),
      'scriptName': value('scriptName').trim(),
      'trustedNpmScripts': trustScripts,
      'nodeArguments':
          mode == 'NODE_ENTRY' ? arguments('nodeArguments') : <String>[],
      'scriptArguments': arguments('scriptArguments'),
      'install': install,
    });
  }

  Widget field(String key, String label,
          {bool required = true, bool lines = false, String? hint}) =>
      Padding(
        padding: const EdgeInsets.only(bottom: 12),
        child: TextFormField(
          controller: fields[key],
          minLines: lines ? 2 : 1,
          maxLines: lines ? 5 : 1,
          keyboardType: key == 'port'
              ? TextInputType.number
              : lines
                  ? TextInputType.multiline
                  : TextInputType.text,
          decoration: InputDecoration(
              labelText: label,
              hintText: hint,
              border: const OutlineInputBorder()),
          validator: (text) {
            if (required && (text ?? '').trim().isEmpty) return 'Required';
            if (key == 'port') {
              final port = int.tryParse(text?.trim() ?? '');
              if (port == null || port < 1024 || port > 65535)
                return 'Enter a port between 1024 and 65535';
            }
            return null;
          },
        ),
      );

  @override
  Widget build(BuildContext context) {
    final scripts = widget.project['scripts'];
    final names = scripts is Map
        ? scripts.keys
        : scripts is List
            ? scripts
            : const [];
    return Scaffold(
      appBar: AppBar(
          title: Text(
              widget.importing ? 'Configure project' : 'Launch configuration')),
      body: Form(
          key: form,
          child: PageList(children: [
            field('name', 'Project name'),
            field('port', 'Port'),
            DropdownButtonFormField<String>(
              initialValue: host,
              isExpanded: true,
              decoration: const InputDecoration(
                  labelText: 'Network binding', border: OutlineInputBorder()),
              items: const [
                DropdownMenuItem(value: '127.0.0.1', child: Text('Localhost')),
                DropdownMenuItem(
                    value: '0.0.0.0', child: Text('All interfaces (LAN)')),
              ],
              onChanged: (value) => setState(() => host = value!),
            ),
            if (host == '0.0.0.0')
              const Padding(
                  padding: EdgeInsets.only(top: 10),
                  child:
                      Text('Devices on your network may reach this server.')),
            const SectionTitle('Launch command'),
            DropdownButtonFormField<String>(
              initialValue: mode,
              isExpanded: true,
              decoration: const InputDecoration(
                  labelText: 'Mode', border: OutlineInputBorder()),
              items: const [
                DropdownMenuItem(
                    value: 'NODE_ENTRY', child: Text('Node entry file')),
                DropdownMenuItem(
                    value: 'NPM_SCRIPT', child: Text('npm script')),
              ],
              onChanged: (value) => setState(() => mode = value!),
            ),
            const SizedBox(height: 12),
            field('workingDirectory', 'Working directory', hint: '.'),
            if (mode == 'NODE_ENTRY') ...[
              field('entryPath', 'Node entry file', hint: 'server.js'),
              field('nodeArguments', 'Node flags (one per line)',
                  required: false,
                  lines: true,
                  hint: '--max-old-space-size=256'),
            ] else ...[
              field('scriptName', 'Script name', hint: 'start'),
              Wrap(spacing: 8, children: [
                for (final name in names)
                  ActionChip(
                      label: Text('$name'),
                      onPressed: () => fields['scriptName']!.text = '$name'),
              ]),
              CheckboxListTile(
                  value: trustScripts,
                  onChanged: (value) =>
                      setState(() => trustScripts = value ?? false),
                  title: const Text('Allow this trusted npm script'),
                  subtitle: const Text(
                      'Supports simple node commands in package.json. npm pre- and post-scripts stay disabled.')),
            ],
            field('scriptArguments', 'Script arguments (one per line)',
                required: false, lines: true),
            if (widget.importing) ...[
              SwitchListTile(
                  value: install,
                  onChanged: (value) => setState(() => install = value),
                  title: const Text('Install required dependencies'),
                  subtitle: const Text(
                      'Dependency lifecycle scripts stay disabled.')),
              CheckboxListTile(
                  value: trusted,
                  onChanged: (value) =>
                      setState(() => trusted = value ?? false),
                  title:
                      const Text('I trust this project and its dependencies'),
                  subtitle: const Text(
                      'Imported code runs under NodeHost’s Android user and can access other projects.')),
            ],
            FilledButton(
                onPressed: (widget.importing && !trusted) ||
                        (mode == 'NPM_SCRIPT' && !trustScripts)
                    ? null
                    : save,
                child: Text(widget.importing
                    ? 'Import project'
                    : 'Save launch configuration')),
          ])),
    );
  }
}
