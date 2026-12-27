import 'dart:async';

import 'package:flutter/material.dart';

import '../../core/ui.dart';
import '../../platform.dart';
import '../code_editor/editor_screen.dart';
import 'git_api.dart';
import 'git_diff.dart';
import 'git_management.dart';

class SourceControlScreen extends StatefulWidget {
  const SourceControlScreen({super.key, required this.project, this.path});
  final GitRow project;
  final String? path;

  @override
  State<SourceControlScreen> createState() => _SourceControlScreenState();
}

class _SourceControlScreenState extends State<SourceControlScreen>
    with WidgetsBindingObserver {
  late final api = GitApi(widget.project['id'] as String);
  final message = TextEditingController();
  final description = TextEditingController();
  final cursor = NodeHostEventCursor();
  final selection = <String>{};
  StreamSubscription<GitRow>? events;
  Timer? debounce, terminalCheck;
  GitRow? status;
  List<GitRow> entries = [];
  String? error;
  String filter = 'Working tree';
  bool loading = false, busy = false, showIgnored = false, expanded = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    events = NodeHost.events.listen((event) {
      final missed = cursor.needsSnapshot(event);
      final type = event['type'].toString();
      if (missed ||
          event['projectId'] == api.projectId &&
              (type.startsWith('git.repository') ||
                  type == 'git.statusChanged' ||
                  type.startsWith('file.') ||
                  type.startsWith('package.') ||
                  type.startsWith('dependency.'))) {
        debounce?.cancel();
        debounce = Timer(const Duration(milliseconds: 300), load);
      }
    }, onError: (_) {});
    unawaited(load());
    if ((widget.project['liveTerminals'] as num? ?? 0) > 0) {
      terminalCheck = Timer.periodic(const Duration(seconds: 4), (_) {
        if (ModalRoute.of(context)?.isCurrent == true) unawaited(load());
      });
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) unawaited(load());
  }

  Future<void> load({bool more = false}) async {
    if (!mounted || loading || busy) return;
    setState(() => loading = true);
    try {
      final next = await api.read('status', {
        'ignored': showIgnored,
        if (widget.path != null) 'path': widget.path,
        if (more) 'offset': status?['nextOffset'],
      });
      if (!mounted) return;
      final changes = NodeHost.maps(next['changes'] ?? []);
      setState(() {
        if (status?['token'] != next['token'] || !more) {
          entries = changes;
          selection.clear();
        } else {
          entries = [...entries, ...changes];
        }
        status = next;
        error = null;
      });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => loading = false);
    }
  }

  Future<void> perform(String method, String title,
      [GitRow values = const {}]) async {
    if (!mounted || busy) return;
    setState(() {
      busy = true;
      error = null;
    });
    String? failure;
    try {
      final result = await api.run(context, method, title, values);
      if (mounted && result?['head'] is String && method == 'commit') {
        final hash = result!['head'] as String;
        gitNotice(context, 'Committed ${hash.substring(0, 12)}');
        message.clear();
        description.clear();
      } else if (mounted && result?['state'] == 'CONFLICT') {
        gitNotice(context, 'Review the unresolved changes.');
      }
    } catch (issue) {
      failure = errorMessage(issue);
    } finally {
      if (mounted) {
        setState(() => busy = false);
        await load();
        if (mounted && failure != null) setState(() => error = failure);
      }
    }
  }

  Future<void> initialize() async {
    final result = await gitFields(context, 'Initialize Git', 'Initialize', {
      'branch': 'Initial branch',
      'name': 'Author name (optional)',
      'email': 'Author email (optional)',
      'url': 'HTTPS remote (optional)',
    }, initial: {
      'branch': 'main'
    });
    if (result == null) return;
    if ((result['name'] as String? ?? '').isEmpty &&
        (result['email'] as String? ?? '').isEmpty) {
      result.remove('name');
      result.remove('email');
    }
    await perform('init', 'Initialize repository', result);
  }

  Future<void> identity() async {
    try {
      final existing = await api.read('identity');
      if (!mounted) return;
      final values = await gitFields(context, 'Repository author',
          'Save author', {'name': 'Author name', 'email': 'Author email'},
          initial: existing);
      if (values != null) await perform('identity.set', 'Save author', values);
    } catch (issue) {
      if (mounted) setState(() => error = errorMessage(issue));
    }
  }

  Future<void> ignore() async {
    try {
      final preview = await api.read('ignore.preview');
      if (!mounted) return;
      final approved = await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          title: const Text('Review .gitignore'),
          content: SizedBox(
              width: 450,
              child: SingleChildScrollView(
                child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      const Text(
                          'Ignore rules apply to untracked files. Tracked files retain their Git history.'),
                      const SizedBox(height: 12),
                      SelectableText(preview['proposed'].toString(),
                          style: const TextStyle(fontFamily: 'monospace')),
                    ]),
              )),
          actions: [
            TextButton(
                onPressed: () => Navigator.pop(context),
                child: const Text('Cancel')),
            FilledButton(
                onPressed: () => Navigator.pop(context, true),
                child: const Text('Apply changes')),
          ],
        ),
      );
      if (approved == true) {
        await perform('ignore.apply', 'Update .gitignore',
            {...preview, 'confirmed': true});
      }
    } catch (issue) {
      if (mounted) setState(() => error = errorMessage(issue));
    }
  }

  Future<void> stage(bool add, {bool all = false, List<String>? paths}) async {
    final selected = paths ?? selection.toList();
    final watched = entries.where((entry) => selected.contains(entry['path']));
    final force =
        add && !all && watched.any((entry) => entry['kind'] == 'ignored');
    final sensitive =
        !all && watched.any((entry) => entry['sensitive'] == true);
    if ((force || sensitive) &&
        !await confirmAction(
            context,
            'Review selected files',
            'The selection includes an ignored or potentially sensitive file. Review its contents before adding it to Git.',
            add ? 'Stage selected' : 'Unstage selected')) return;
    await perform(
        add ? 'stage' : 'unstage', add ? 'Stage changes' : 'Unstage changes', {
      'token': status?['token'],
      'all': all,
      'paths': selected,
      'ignored': showIgnored,
      'forceIgnored': force,
      'confirmed': force || sensitive,
    });
  }

  Future<void> commit({bool merge = false}) async {
    if (message.text.trim().isEmpty) {
      setState(() => error = 'Enter a commit message.');
      return;
    }
    final sensitive =
        entries.any((entry) => isStaged(entry) && entry['sensitive'] == true);
    final verb = merge ? 'Continue merge' : 'Create commit';
    if (!await confirmAction(
        context,
        verb,
        sensitive
            ? 'The index includes potentially sensitive files. Review the staged diff before confirming.'
            : 'Create a commit from the staged changes using the repository author.',
        verb)) return;
    await perform(merge ? 'mergeContinue' : 'commit', verb, {
      'token': status?['token'],
      'ignored': showIgnored,
      'message': message.text.trim(),
      'description': description.text,
      'confirmed': true,
      'confirmSensitive': sensitive,
    });
  }

  void openFile(String path) => gitPage<void>(
      context, SourceEditorScreen(project: widget.project, initialPath: path));

  void openDiff(String mode, [String? path]) => gitPage<void>(
      context,
      GitDiffScreen(
          api: api,
          title:
              path ?? (mode == 'staged' ? 'Staged diff' : 'Working-tree diff'),
          args: {'mode': mode, if (path != null) 'path': path},
          openFile: openFile));

  Future<void> page(Widget child) async {
    await gitPage<void>(context, child);
    await load();
  }

  static bool isStaged(GitRow entry) =>
      entry['index'] != '.' && entry['kind'] != 'conflict';
  static bool isUnstaged(GitRow entry) =>
      entry['worktree'] != '.' &&
      !{'ignored', 'conflict'}.contains(entry['kind']);

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    events?.cancel();
    debounce?.cancel();
    terminalCheck?.cancel();
    message.dispose();
    description.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final state = status;
    final staged = entries.where(isStaged).length;
    final conflicts =
        entries.where((entry) => entry['kind'] == 'conflict').length;
    final rows = entries.where((entry) {
      if (widget.path != null && entry['path'] != widget.path) return false;
      return switch (filter) {
        'Staged' => isStaged(entry),
        'Conflicts' => entry['kind'] == 'conflict',
        'Ignored' => entry['kind'] == 'ignored',
        _ => isUnstaged(entry) || entry['kind'] == 'conflict',
      };
    }).toList();
    return Scaffold(
      appBar: AppBar(
        title: Text(
            widget.path == null ? 'Source Control' : 'File source control'),
        actions: [
          IconButton(
              tooltip: 'Refresh Git status',
              onPressed: busy ? null : load,
              icon: const Icon(Icons.refresh)),
          if (state?['initialized'] == true)
            PopupMenuButton<String>(
              tooltip: 'Repository actions',
              onSelected: (name) => switch (name) {
                'Author identity' => identity(),
                '.gitignore' => ignore(),
                'Operation history' => page(GitOperationHistory(api: api)),
                _ => page(GitStashScreen(api: api)),
              },
              itemBuilder: (_) => [
                'Author identity',
                '.gitignore',
                'Stashes',
                'Operation history'
              ]
                  .map((item) => PopupMenuItem(value: item, child: Text(item)))
                  .toList(),
            ),
        ],
      ),
      body: LayoutBuilder(builder: (context, constraints) {
        final margin = constraints.maxWidth > 900
            ? (constraints.maxWidth - 860) / 2
            : 16.0;
        return RefreshIndicator(
          onRefresh: load,
          child: CustomScrollView(
            physics: const AlwaysScrollableScrollPhysics(),
            slivers: [
              SliverPadding(
                padding: EdgeInsets.fromLTRB(margin, 16, margin, 8),
                sliver: SliverList.list(children: [
                  Text(widget.project['name'].toString(),
                      style: Theme.of(context).textTheme.headlineSmall),
                  if (widget.path != null) Text(widget.path!),
                  if (error != null) ErrorNotice(error!, retry: load),
                  if (busy || loading) const LinearProgressIndicator(),
                  if (state?['initialized'] == false) ...[
                    const SizedBox(height: 12),
                    const Text(
                        'This project can track source changes in a local Git repository.'),
                    const SizedBox(height: 12),
                    FilledButton.icon(
                        icon: const Icon(Icons.account_tree_outlined),
                        label: const Text('Initialize Git'),
                        onPressed: busy ? null : initialize),
                  ],
                  if (state?['initialized'] == true) ...[
                    const SizedBox(height: 10),
                    Wrap(spacing: 8, runSpacing: 4, children: [
                      Chip(
                          avatar:
                              const Icon(Icons.account_tree_outlined, size: 18),
                          label: Text(
                              state?['branch']?.toString() ?? 'Detached HEAD')),
                      if (state?['head'] case final String hash)
                        Chip(label: Text(hash.substring(0, 12))),
                      Chip(
                          label: Text(state?['dirty'] == true
                              ? 'Changes present'
                              : 'Clean worktree')),
                    ]),
                    if (state?['upstream'] != null)
                      Text(
                          '${state?['upstream']} · ${state?['ahead'] ?? '—'} ahead · ${state?['behind'] ?? '—'} behind'),
                    const SizedBox(height: 12),
                    Wrap(spacing: 8, runSpacing: 4, children: [
                      OutlinedButton(
                          onPressed: busy
                              ? null
                              : () => page(GitBranchesScreen(api: api)),
                          child: const Text('Branches')),
                      OutlinedButton(
                          onPressed: busy
                              ? null
                              : () => page(GitRemotesScreen(api: api)),
                          child: const Text('Remotes, fetch and push')),
                      OutlinedButton(
                          onPressed: busy
                              ? null
                              : () => page(GitHistoryScreen(
                                  api: api,
                                  path: widget.path,
                                  openFile: openFile)),
                          child: const Text('Commit history')),
                    ]),
                    if (conflicts > 0 || state?['merging'] == true)
                      ListTile(
                        contentPadding: EdgeInsets.zero,
                        leading: const Icon(Icons.warning_amber_outlined),
                        title: Text(conflicts > 0
                            ? '$conflicts unresolved conflicts'
                            : 'Merge ready for review'),
                        trailing: state?['merging'] == true
                            ? TextButton(
                                onPressed: busy
                                    ? null
                                    : () async {
                                        if (await confirmAction(
                                            context,
                                            'Abort merge?',
                                            'Abort this merge and remove its current resolution changes.',
                                            'Abort merge')) {
                                          await perform(
                                              'mergeAbort',
                                              'Abort merge',
                                              {'confirmed': true});
                                        }
                                      },
                                child: const Text('Abort merge'))
                            : null,
                        onTap: conflicts == 0
                            ? null
                            : () => setState(() => filter = 'Conflicts'),
                      ),
                    const SectionTitle('Changes'),
                    Wrap(spacing: 8, children: [
                      for (final name in [
                        'Working tree',
                        'Staged',
                        if (conflicts > 0) 'Conflicts',
                        if (showIgnored) 'Ignored'
                      ])
                        ChoiceChip(
                            label: Text(name),
                            selected: filter == name,
                            onSelected: (_) => setState(() {
                                  filter = name;
                                  selection.clear();
                                })),
                    ]),
                    Wrap(spacing: 8, children: [
                      TextButton(
                          onPressed: busy
                              ? null
                              : () => openDiff(
                                  filter == 'Staged' ? 'staged' : 'unstaged'),
                          child: const Text('Preview diff')),
                      if (widget.path == null)
                        TextButton(
                            onPressed: busy ||
                                    filter == 'Conflicts' ||
                                    filter == 'Ignored'
                                ? null
                                : () => stage(filter != 'Staged',
                                    all: selection.isEmpty),
                            child: Text(selection.isEmpty
                                ? (filter == 'Staged'
                                    ? 'Unstage all'
                                    : 'Stage eligible')
                                : (filter == 'Staged'
                                    ? 'Unstage selected'
                                    : 'Stage selected'))),
                      TextButton(
                          onPressed: busy
                              ? null
                              : () {
                                  setState(() {
                                    showIgnored = !showIgnored;
                                    if (showIgnored) filter = 'Ignored';
                                    if (!showIgnored && filter == 'Ignored')
                                      filter = 'Working tree';
                                  });
                                  unawaited(load());
                                },
                          child: Text(
                              showIgnored ? 'Hide ignored' : 'Show ignored')),
                    ]),
                  ],
                ]),
              ),
              if (state?['initialized'] == true)
                SliverPadding(
                  padding: EdgeInsets.symmetric(horizontal: margin),
                  sliver: SliverList.builder(
                      itemCount: rows.isEmpty ? 1 : rows.length,
                      itemBuilder: (context, index) {
                        if (rows.isEmpty)
                          return const ListTile(
                              title: Text('No files in this view'));
                        final row = rows[index];
                        final path = row['path'] as String;
                        final kind = row['kind'] as String;
                        return ListTile(
                          contentPadding: EdgeInsets.zero,
                          leading: kind == 'conflict'
                              ? const Icon(Icons.warning_amber_outlined)
                              : Checkbox(
                                  value: selection.contains(path),
                                  semanticLabel: 'Select $path',
                                  onChanged: busy
                                      ? null
                                      : (selected) => setState(() {
                                            if (selected == true) {
                                              selection.add(path);
                                            } else {
                                              selection.remove(path);
                                            }
                                          })),
                          title: Text(path),
                          subtitle: Text(
                              'Index ${row['index']} · Worktree ${row['worktree']}'
                              '${row['originalPath'] == null ? '' : '\nFrom ${row['originalPath']}'}'),
                          trailing: kind == 'conflict'
                              ? const Icon(Icons.chevron_right)
                              : PopupMenuButton<String>(
                                  tooltip: 'Git actions for $path',
                                  onSelected: (action) {
                                    if (action == 'Open in editor')
                                      openFile(path);
                                    if (action == 'Stage')
                                      unawaited(stage(true, paths: [path]));
                                    if (action == 'Unstage')
                                      unawaited(stage(false, paths: [path]));
                                    if (action == 'History')
                                      unawaited(page(GitHistoryScreen(
                                          api: api,
                                          path: path,
                                          openFile: openFile)));
                                  },
                                  itemBuilder: (_) => [
                                    'Open in editor',
                                    if (isUnstaged(row) || kind == 'ignored')
                                      'Stage',
                                    if (isStaged(row)) 'Unstage',
                                    'History'
                                  ]
                                      .map((name) => PopupMenuItem(
                                          value: name, child: Text(name)))
                                      .toList(),
                                ),
                          onTap: kind == 'conflict'
                              ? () => page(GitConflictScreen(
                                  api: api, path: path, openFile: openFile))
                              : () => openDiff(
                                  filter == 'Staged' ? 'staged' : 'unstaged',
                                  path),
                        );
                      }),
                ),
              if (state?['initialized'] == true)
                SliverPadding(
                  padding: EdgeInsets.fromLTRB(margin, 0, margin, 28),
                  sliver: SliverList.list(children: [
                    if (state?['nextOffset'] != null)
                      TextButton(
                          onPressed: loading ? null : () => load(more: true),
                          child: const Text('Load more files')),
                    if (widget.path == null) ...[
                      const SectionTitle('Commit'),
                      Text(
                          '$staged staged ${staged == 1 ? 'file' : 'files'} on this page'),
                      TextField(
                          controller: message,
                          decoration: const InputDecoration(
                              labelText: 'Commit message')),
                      if (expanded)
                        TextField(
                            controller: description,
                            maxLines: 3,
                            decoration: const InputDecoration(
                                labelText: 'Description (optional)')),
                      Wrap(spacing: 8, runSpacing: 8, children: [
                        TextButton(
                            onPressed: () =>
                                setState(() => expanded = !expanded),
                            child: Text(expanded
                                ? 'Hide description'
                                : 'Add description')),
                        TextButton(
                            onPressed: busy ? null : identity,
                            child: const Text('Edit author')),
                      ]),
                      FilledButton.icon(
                        onPressed: busy ||
                                conflicts > 0 ||
                                (staged == 0 && state?['merging'] != true)
                            ? null
                            : () async {
                                try {
                                  await commit(
                                      merge: state?['merging'] == true);
                                } catch (issue) {
                                  if (mounted)
                                    setState(() => error = errorMessage(issue));
                                }
                              },
                        icon: const Icon(Icons.check),
                        label: Text(state?['merging'] == true
                            ? 'Continue merge'
                            : 'Commit staged changes'),
                      ),
                    ],
                  ]),
                ),
            ],
          ),
        );
      }),
    );
  }
}
