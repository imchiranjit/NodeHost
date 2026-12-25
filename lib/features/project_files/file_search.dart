import 'dart:async';

import 'package:flutter/material.dart';

import '../../core/ui.dart';
import 'files_api.dart';

class ProjectSearchScreen extends StatefulWidget {
  const ProjectSearchScreen({super.key, required this.api});
  final ProjectFilesApi api;

  @override
  State<ProjectSearchScreen> createState() => _ProjectSearchScreenState();
}

class _ProjectSearchScreenState extends State<ProjectSearchScreen> {
  final query = TextEditingController(),
      extension = TextEditingController(),
      replace = TextEditingController();
  bool exact = false, words = false, replacing = false, limited = false;
  String? busy, error;
  List<Map<String, dynamic>>? rows;
  Map<String, dynamic>? previewArgs;

  Future<void> search({bool apply = false}) async {
    if (busy != null || query.text.isEmpty) return;
    final data = {
      'query': query.text,
      'extensions': extension.text,
      'caseSensitive': exact,
      'wholeWord': words,
      'replacement': replace.text,
    };
    final preview = rows;
    if (apply &&
        (previewArgs == null ||
            preview == null ||
            data.entries.any((item) => previewArgs![item.key] != item.value))) {
      setState(() => error = 'Preview the current search before applying it.');
      return;
    }
    if (apply &&
        !await confirmAction(
            context,
            'Apply project replacements?',
            'This will update ${preview!.length} previewed files with recovery copies.',
            'Apply replacements')) return;
    if (!mounted) return;
    final job = 'search_${DateTime.now().microsecondsSinceEpoch}';
    final replacementMode = replacing;
    setState(() {
      busy = job;
      error = null;
    });
    try {
      final result = await widget.api.map(
        apply
            ? 'files.replaceApply'
            : replacementMode
                ? 'files.replacePreview'
                : 'files.search',
        {
          'jobId': job,
          ...data,
          if (apply) ...{'confirmed': true, 'preview': preview}
        },
      );
      if (!mounted) return;
      if (apply) {
        setState(() {
          rows = null;
          previewArgs = null;
        });
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(
            content:
                Text('Updated ${(result['completed'] as List).length} files')));
      } else {
        setState(() {
          rows = (result['results'] as List)
              .map((item) => Map<String, dynamic>.from(item as Map))
              .toList();
          limited = result['truncated'] == true;
          previewArgs = replacementMode ? data : null;
        });
      }
    } catch (failure) {
      if (mounted) {
        final status = await widget.api.call('files.job', {'jobId': job});
        final completed =
            status is Map ? (status['completed'] as List?)?.length ?? 0 : 0;
        if (mounted)
          setState(() => error =
              '${errorMessage(failure)}${completed > 0 ? ' $completed completed.' : ''}');
      }
    } finally {
      if (mounted) setState(() => busy = null);
    }
  }

  @override
  void dispose() {
    if (busy != null)
      unawaited(widget.api.call('files.cancel', {'jobId': busy}));
    query.dispose();
    extension.dispose();
    replace.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('Search project')),
        body: CustomScrollView(
          slivers: [
            SliverPadding(
              padding: const EdgeInsets.all(16),
              sliver: SliverList.list(children: [
                TextField(
                    controller: query,
                    maxLength: 256,
                    enabled: busy == null,
                    onSubmitted: (_) => search(),
                    decoration: const InputDecoration(
                        labelText: 'Find text', counterText: '')),
                TextField(
                    controller: extension,
                    enabled: busy == null,
                    decoration: const InputDecoration(
                        labelText: 'Extensions, separated by commas')),
                Wrap(
                  spacing: 8,
                  children: [
                    FilterChip(
                        label: const Text('Match case'),
                        selected: exact,
                        onSelected: busy == null
                            ? (value) => setState(() => exact = value)
                            : null),
                    FilterChip(
                        label: const Text('Whole word'),
                        selected: words,
                        onSelected: busy == null
                            ? (value) => setState(() => words = value)
                            : null),
                    FilterChip(
                        label: const Text('Replace'),
                        selected: replacing,
                        onSelected: busy == null
                            ? (value) => setState(() {
                                  replacing = value;
                                  rows = null;
                                  previewArgs = null;
                                })
                            : null),
                  ],
                ),
                if (replacing)
                  TextField(
                      controller: replace,
                      enabled: busy == null,
                      decoration:
                          const InputDecoration(labelText: 'Replace with')),
                const SizedBox(height: 8),
                Wrap(
                  spacing: 8,
                  children: [
                    FilledButton(
                        onPressed: busy == null ? search : null,
                        child: Text(replacing ? 'Preview changes' : 'Find')),
                    if (busy != null)
                      TextButton(
                          onPressed: () =>
                              widget.api.call('files.cancel', {'jobId': busy}),
                          child: const Text('Cancel')),
                    if (replacing &&
                        previewArgs != null &&
                        rows?.isNotEmpty == true)
                      OutlinedButton(
                          onPressed:
                              busy == null ? () => search(apply: true) : null,
                          child: const Text('Apply preview')),
                  ],
                ),
                if (busy != null)
                  const LinearProgressIndicator(
                      semanticsLabel: 'Searching project'),
                if (error != null) ErrorNotice(error!),
                if (rows?.isEmpty == true) const Text('No matches'),
                if (rows != null && limited)
                  const Text(
                      'Search reached its limit. Narrow the search for more results.'),
              ]),
            ),
            if (rows case final matches?)
              SliverList.builder(
                itemCount: matches.length,
                itemBuilder: (context, index) {
                  final match = matches[index];
                  return ListTile(
                    title: Text(replacing
                        ? '${match['path']}'
                        : '${match['path']} · ${match['line']}:${match['column']}'),
                    subtitle: Text(replacing
                        ? '${match['count']} replacements'
                        : '${match['context']}'),
                    onTap:
                        replacing ? null : () => Navigator.pop(context, match),
                  );
                },
              ),
          ],
        ),
      );
}
