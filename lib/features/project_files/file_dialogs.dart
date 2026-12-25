import 'package:flutter/material.dart';

import '../../core/ui.dart';
import 'files_api.dart';

Future<String?> askText(BuildContext context, String title,
    {String initial = '',
    String label = 'Name',
    String action = 'Continue'}) async {
  var value = initial;
  return showDialog<String>(
    context: context,
    builder: (context) => AlertDialog(
      title: Text(title),
      content: TextFormField(
        initialValue: initial,
        autofocus: true,
        decoration: InputDecoration(labelText: label),
        onChanged: (text) => value = text,
        onFieldSubmitted: (_) => Navigator.pop(context, value),
      ),
      actions: [
        TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('Cancel')),
        FilledButton(
            onPressed: () => Navigator.pop(context, value),
            child: Text(action)),
      ],
    ),
  );
}

Future<String?> conflictChoice(BuildContext context) => showDialog<String>(
      context: context,
      builder: (context) => SimpleDialog(
        title: const Text('If a destination already exists'),
        children: [
          for (final option in const {
            'replace': 'Replace',
            'keepBoth': 'Keep both',
            'skip': 'Skip',
            'cancel': 'Stop at conflict',
          }.entries)
            SimpleDialogOption(
              onPressed: () => Navigator.pop(context, option.key),
              child: Padding(
                padding: const EdgeInsets.symmetric(vertical: 8),
                child: Text(option.value),
              ),
            ),
          SimpleDialogOption(
            onPressed: () => Navigator.pop(context),
            child: const Padding(
              padding: EdgeInsets.symmetric(vertical: 8),
              child: Text('Cancel operation'),
            ),
          ),
        ],
      ),
    );

Future<String?> chooseDirectory(
        BuildContext context, ProjectFilesApi api, String initial) =>
    showDialog<String>(
      context: context,
      builder: (_) => _DirectoryDialog(api: api, initial: initial),
    );

Future<String?> chooseProjectFile(
        BuildContext context, ProjectFilesApi api, String initial) =>
    showDialog<String>(
      context: context,
      builder: (_) =>
          _DirectoryDialog(api: api, initial: initial, chooseFile: true),
    );

class _DirectoryDialog extends StatefulWidget {
  const _DirectoryDialog(
      {required this.api, required this.initial, this.chooseFile = false});
  final ProjectFilesApi api;
  final String initial;
  final bool chooseFile;

  @override
  State<_DirectoryDialog> createState() => _DirectoryDialogState();
}

class _DirectoryDialogState extends State<_DirectoryDialog> {
  late String path = widget.initial;
  int offset = 0;
  late Future<Map<String, dynamic>> listing = load();

  Future<Map<String, dynamic>> load() => widget.api.map('files.list',
      {'relativePath': path, 'offset': offset, 'showHidden': true});

  void open(String next, [int page = 0]) => setState(() {
        path = next;
        offset = page;
        listing = load();
      });

  @override
  Widget build(BuildContext context) => AlertDialog(
        title: Text(
            widget.chooseFile ? 'Open project file' : 'Choose a destination'),
        content: SizedBox(
          width: 420,
          height: 320,
          child: Column(
            children: [
              ListTile(
                title: Text(path.isEmpty ? 'Project root' : path),
                leading: IconButton(
                  tooltip: 'Parent folder',
                  onPressed: path.isEmpty
                      ? null
                      : () => open(path.contains('/')
                          ? path.substring(0, path.lastIndexOf('/'))
                          : ''),
                  icon: const Icon(Icons.arrow_upward),
                ),
              ),
              Expanded(
                child: FutureBuilder(
                  future: listing,
                  builder: (context, snapshot) {
                    if (snapshot.hasError)
                      return ErrorNotice(errorMessage(snapshot.error!));
                    if (!snapshot.hasData)
                      return const Center(child: CircularProgressIndicator());
                    final data = snapshot.data!;
                    final directories = (data['entries'] as List)
                        .map((row) =>
                            FileEntry(Map<String, dynamic>.from(row as Map)))
                        .where((entry) =>
                            entry.directory ||
                            widget.chooseFile && entry.type == 'file')
                        .toList();
                    final more = data['hasMore'] == true;
                    return ListView.builder(
                      itemCount: directories.length +
                          (more ? 1 : 0) +
                          (offset > 0 ? 1 : 0),
                      itemBuilder: (context, index) {
                        if (offset > 0 && index == 0) {
                          return TextButton(
                              onPressed: () => open(path, offset - 100),
                              child: const Text('Previous page'));
                        }
                        final item = index - (offset > 0 ? 1 : 0);
                        if (item == directories.length) {
                          return TextButton(
                              onPressed: () => open(path, offset + 100),
                              child: const Text('Next page'));
                        }
                        final entry = directories[item];
                        return ListTile(
                          leading: Icon(entry.directory
                              ? Icons.folder_outlined
                              : Icons.description_outlined),
                          title: Text(entry.name),
                          onTap: () => entry.directory
                              ? open(entry.path)
                              : Navigator.pop(context, entry.path),
                        );
                      },
                    );
                  },
                ),
              ),
            ],
          ),
        ),
        actions: [
          TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('Cancel')),
          if (!widget.chooseFile)
            FilledButton(
                onPressed: () => Navigator.pop(context, path),
                child: const Text('Use this folder')),
        ],
      );
}
