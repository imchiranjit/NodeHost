import 'dart:typed_data';

import 'package:flutter/material.dart';

import '../../core/ui.dart';
import 'files_api.dart';

class FilePreviewScreen extends StatefulWidget {
  const FilePreviewScreen(
      {super.key, required this.api, required this.path, this.export});
  final ProjectFilesApi api;
  final String path;
  final VoidCallback? export;

  @override
  State<FilePreviewScreen> createState() => _FilePreviewScreenState();
}

class _FilePreviewScreenState extends State<FilePreviewScreen> {
  late Future<Map<String, dynamic>> preview = load();

  Future<Map<String, dynamic>> load() =>
      widget.api.map('files.preview', {'relativePath': widget.path});

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(
          title: Text(widget.path.split('/').last),
          actions: [
            if (widget.export != null)
              IconButton(
                  tooltip: 'Export file',
                  onPressed: widget.export,
                  icon: const Icon(Icons.download_outlined)),
          ],
        ),
        body: FutureBuilder(
          future: preview,
          builder: (context, snapshot) {
            if (snapshot.hasError) {
              return Padding(
                padding: const EdgeInsets.all(16),
                child: ErrorNotice(errorMessage(snapshot.error!),
                    retry: () => setState(() => preview = load())),
              );
            }
            final data = snapshot.data;
            if (data == null)
              return const Center(child: CircularProgressIndicator());
            return ListView(
              padding: const EdgeInsets.all(16),
              children: [
                SelectableText(widget.path),
                const SizedBox(height: 8),
                Text(
                    '${data['type']} · ${data['size'] ?? '—'} bytes · ${data['modifiedAt']}'),
                const SizedBox(height: 16),
                if (data['image'] case final Uint8List image)
                  Image.memory(image,
                      cacheWidth: 1600,
                      semanticLabel: widget.path,
                      fit: BoxFit.contain,
                      errorBuilder: (_, __, ___) =>
                          const Text('Image could not be decoded.')),
                if (data['text'] case final String text)
                  SelectableText(text.isEmpty ? 'Empty file' : text,
                      style: const TextStyle(fontFamily: 'monospace')),
                if (data['hex'] case final String hex)
                  SelectableText(hex,
                      style: const TextStyle(fontFamily: 'monospace')),
                if (data['truncated'] == true)
                  const Text('Showing the first 4 KiB.'),
              ],
            );
          },
        ),
      );
}
