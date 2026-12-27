import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../core/ui.dart';
import '../../platform.dart';
import '../terminal/terminal_screen.dart';
import '../code_editor/editor_screen.dart';
import '../package_manager/package_manager_screen.dart';
import '../source_control/git_api.dart';
import '../source_control/source_control_screen.dart';
import 'file_dialogs.dart';
import 'file_preview.dart';
import 'file_recovery.dart';
import 'file_search.dart';
import 'files_api.dart';

class FileExplorer extends StatefulWidget {
  const FileExplorer({super.key, required this.project});
  final Map<String, dynamic> project;

  @override
  State<FileExplorer> createState() => _FileExplorerState();
}

class _FileExplorerState extends State<FileExplorer> {
  late final api = ProjectFilesApi(widget.project['id'] as String);
  late Map<String, dynamic> project = widget.project;
  final selected = <String>{};
  final query = TextEditingController();
  final scroll = ScrollController();
  List<FileEntry> entries = [];
  late final git = GitApi(api.id);
  bool repository = false;
  Map<String, String> gitBadges = {};
  String directory = '', sort = 'name';
  String? failure, jobId, jobLabel;
  Map<String, dynamic>? progress;
  bool loading = false, more = false, hidden = false, dependencies = false;
  bool ascending = true, grid = false, filtering = false, moving = false;
  int request = 0;
  StreamSubscription<Map<String, dynamic>>? events;
  final eventCursor = NodeHostEventCursor();
  Timer? delay;
  List<String>? transfer;

  @override
  void initState() {
    super.initState();
    events = NodeHost.events.listen(onEvent, onError: (_) {});
    scroll.addListener(() {
      if (more && !loading && scroll.position.extentAfter < 300)
        load(append: true);
    });
    load();
  }

  void onEvent(Map<String, dynamic> event) {
    final type = '${event['type']}';
    final reconcile = eventCursor.needsSnapshot(event);
    if (event['projectId'] != api.id && !reconcile) return;
    if (type == 'file.operationProgress' && jobId != null) {
      final payload = NodeHost.map(event['payload']);
      if (payload['jobId'] == jobId && mounted)
        setState(() => progress = payload);
    } else if (reconcile ||
        {
          'file.created',
          'file.modified',
          'file.deleted',
          'file.moved',
          'file.renamed',
          'git.repositoryChanged',
          'git.statusChanged',
          'package.manifestChanged',
          'snapshot.required'
        }.contains(type)) {
      delay?.cancel();
      delay = Timer(const Duration(milliseconds: 250), () => load());
    }
    if (type.startsWith('server.') ||
        type == 'dependency.invalidated' ||
        reconcile ||
        type == 'file.warning') {
      refreshProject();
    }
  }

  Future<void> refreshProject() async {
    try {
      final rows = await NodeHost.projects();
      final row = rows.where((row) => row['id'] == api.id).firstOrNull;
      if (mounted && row != null) setState(() => project = row);
    } catch (_) {
      // The file listing remains usable if a status refresh fails.
    }
  }

  Future<void> load({bool append = false}) async {
    if (!mounted) return;
    final ticket = ++request;
    setState(() {
      loading = true;
      failure = null;
    });
    try {
      final response = await api.map('files.list', {
        'relativePath': directory,
        'limit': 100,
        'offset': append ? entries.length : 0,
        'query': query.text,
        'sortBy': sort,
        'ascending': ascending,
        'showHidden': hidden,
        'showDependencies': dependencies,
      });
      if (!mounted || ticket != request) return;
      final rows = NodeHost.maps(response['entries']).map(FileEntry.new);
      if (!append) unawaited(loadGit(ticket));
      setState(() {
        entries = append ? [...entries, ...rows] : rows.toList();
        more = response['hasMore'] == true;
      });
    } catch (error) {
      if (mounted && ticket == request)
        setState(() => failure = errorMessage(error));
    } finally {
      if (mounted && ticket == request) setState(() => loading = false);
    }
  }

  Future<void> loadGit(int ticket) async {
    try {
      final state = await git.read('status', {
        'ignored': hidden,
        'limit': 500,
        if (directory.isNotEmpty) ...{'path': directory, 'directory': true},
      });
      if (!mounted || ticket != request) return;
      final badges = <String, String>{};
      for (final row in NodeHost.maps(state['changes'] ?? [])) {
        final path = row['path'] as String;
        badges[path] = switch (row['kind']) {
          'ignored' => 'Ignored',
          'conflict' => 'Git conflict',
          'untracked' => 'Git untracked',
          _ => 'Git ${row['index']}/${row['worktree']}',
        };
        final parts = path.split('/');
        for (var index = 1; index < parts.length; index++) {
          final parent = parts.take(index).join('/');
          if (row['kind'] != 'ignored')
            badges.putIfAbsent(parent, () => 'Git changes');
        }
      }
      setState(() {
        repository = state['initialized'] == true;
        gitBadges = badges;
      });
    } catch (_) {
      if (mounted && ticket == request) setState(() => gitBadges = {});
    }
  }

  Future<void> sourceControl([String? path]) async {
    await gitPage<void>(
        context, SourceControlScreen(project: project, path: path));
    await load();
  }

  void navigate(String path) {
    setState(() {
      directory = path;
      selected.clear();
      query.clear();
      entries = [];
      more = false;
    });
    if (scroll.hasClients) scroll.jumpTo(0);
    load();
  }

  Future<void> operation(
      String label, String method, Map<String, dynamic> args) async {
    if (jobId != null) return;
    final id =
        'file_${DateTime.now().microsecondsSinceEpoch}_${math.Random().nextInt(100000)}';
    setState(() {
      jobId = id;
      jobLabel = label;
      progress = null;
      failure = null;
    });
    try {
      await api.call(method, {'jobId': id, ...args});
      if (mounted) setState(selected.clear);
      await load();
    } catch (error) {
      Map<String, dynamic>? status;
      try {
        final value = await api.call('files.job', {'jobId': id});
        if (value != null) status = NodeHost.map(value);
      } catch (_) {}
      final completed = (status?['completed'] as List?)?.length ?? 0;
      if (mounted) {
        await load();
        if (mounted)
          setState(() => failure =
              '${errorMessage(error)}${completed > 0 ? ' $completed completed.' : ''}');
      }
    } finally {
      if (mounted)
        setState(() {
          jobId = null;
          jobLabel = null;
          progress = null;
        });
    }
  }

  Future<void> create(bool folder) async {
    final name = await askText(context, folder ? 'New folder' : 'New file',
        action: 'Create');
    if (name == null || !mounted) return;
    await operation(
        'Creating',
        folder ? 'files.createDirectory' : 'files.create',
        {'relativePath': ProjectFilesApi.join(directory, name)});
  }

  Future<void> openEditor([String? path, int? line, int? column]) async {
    await Navigator.of(context).push(MaterialPageRoute(
      builder: (_) => SourceEditorScreen(
        project: project,
        initialPath: path,
        initialLine: line,
        initialColumn: column,
      ),
    ));
    await load();
    await refreshProject();
  }

  Future<void> open(FileEntry entry) async {
    if (selected.isNotEmpty) {
      select(entry);
    } else if (entry.directory) {
      navigate(entry.path);
    } else if (entry.type == 'file' &&
        entry.editable &&
        !const {'png', 'jpg', 'jpeg', 'webp', 'gif', 'mp3', 'mp4', 'zip', 'pdf'}
            .contains(entry.name.split('.').last.toLowerCase())) {
      await openEditor(entry.path);
    } else {
      await preview(entry);
    }
  }

  Future<void> preview(FileEntry entry) => Navigator.of(context).push(
        MaterialPageRoute(
          builder: (_) => FilePreviewScreen(
              api: api,
              path: entry.path,
              export: entry.type == 'file'
                  ? () => export([entry.path], zip: false)
                  : null),
        ),
      );

  void select(FileEntry entry) => setState(() {
        if (!selected.add(entry.path)) selected.remove(entry.path);
      });

  Future<void> remove(List<String> paths) async {
    if (!await confirmAction(
        context,
        'Move to trash?',
        '${paths.length} selected item(s) will move to project trash.',
        'Move to trash')) return;
    if (mounted)
      await operation('Moving to trash', 'files.delete', {'paths': paths});
  }

  Future<void> cutOrCopy(List<String> paths, bool cut) async {
    final dest = await chooseDirectory(context, api, directory);
    if (dest == null || !mounted) return;
    final choice = await conflictChoice(context);
    if (choice == null || !mounted) return;
    await operation(
        cut ? 'Moving' : 'Copying', cut ? 'files.move' : 'files.copy', {
      'paths': paths,
      'destinationDirectory': dest,
      'conflict': choice,
    });
  }

  Future<void> paste() async {
    final paths = transfer;
    if (paths == null) return;
    final choice = await conflictChoice(context);
    if (choice == null || !mounted) return;
    await operation(
        moving ? 'Moving' : 'Copying', moving ? 'files.move' : 'files.copy', {
      'paths': paths,
      'destinationDirectory': directory,
      'conflict': choice,
    });
    if (mounted) setState(() => transfer = null);
  }

  Future<void> import() async {
    final mode = await showModalBottomSheet<String>(
      context: context,
      builder: (context) => SafeArea(
        child: Wrap(
          children: [
            for (final item in const {
              'single': 'Single file',
              'multiple': 'Multiple files',
              'zip': 'ZIP contents',
              'tree': 'Folder',
            }.entries)
              ListTile(
                  title: Text(item.value),
                  onTap: () => Navigator.pop(context, item.key)),
          ],
        ),
      ),
    );
    if (mode == null || !mounted) return;
    try {
      final uris = await api.call('files.pick', {'mode': mode}) as List;
      if (uris.isEmpty || !mounted) return;
      final choice = await conflictChoice(context);
      if (choice != null && mounted) {
        await operation('Importing', 'files.import', {
          'relativePath': directory,
          'uris': uris,
          'mode': mode,
          'conflict': choice,
        });
      }
    } catch (error) {
      if (mounted) setState(() => failure = errorMessage(error));
    }
  }

  Future<void> export(List<String> paths,
      {required bool zip, bool share = false}) async {
    var includeSensitive = !zip && paths.any(ProjectFilesApi.sensitive);
    var includeConfig = false;
    if (zip) {
      final options = await showDialog<(bool, bool)>(
        context: context,
        builder: (context) => StatefulBuilder(
          builder: (context, update) => AlertDialog(
            title: Text(share ? 'Share source ZIP' : 'Export source ZIP'),
            content: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                CheckboxListTile(
                  contentPadding: EdgeInsets.zero,
                  title: const Text('Include .env files and dependencies'),
                  subtitle:
                      const Text('Source files may contain plaintext secrets.'),
                  value: includeSensitive,
                  onChanged: (value) =>
                      update(() => includeSensitive = value == true),
                ),
                CheckboxListTile(
                  contentPadding: EdgeInsets.zero,
                  title: const Text('Include basic launch settings'),
                  value: includeConfig,
                  onChanged: (value) =>
                      update(() => includeConfig = value == true),
                ),
              ],
            ),
            actions: [
              TextButton(
                  onPressed: () => Navigator.pop(context),
                  child: const Text('Cancel')),
              FilledButton(
                onPressed: () =>
                    Navigator.pop(context, (includeSensitive, includeConfig)),
                child: Text(share ? 'Share' : 'Choose destination'),
              ),
            ],
          ),
        ),
      );
      if (options == null || !mounted) return;
      (includeSensitive, includeConfig) = options;
    } else if (includeSensitive &&
        !await confirmAction(
            context,
            'Include sensitive source?',
            'This source can contain plaintext secrets.',
            share ? 'Share' : 'Export')) {
      return;
    }
    if (!mounted) return;
    try {
      final uri = share
          ? null
          : await api.call('files.exportDestination', {
              'zip': zip,
              'name':
                  zip ? 'nodehost-source.zip' : paths.single.split('/').last,
            });
      if (!mounted || !share && uri == null) return;
      await operation(share ? 'Preparing share' : 'Exporting',
          share ? 'files.share' : 'files.export', {
        'paths': paths,
        'zip': zip,
        'uri': uri,
        'includeSensitive': includeSensitive,
        'includeConfig': includeConfig,
      });
    } catch (error) {
      if (mounted) setState(() => failure = errorMessage(error));
    }
  }

  Future<void> entryAction(FileEntry entry, String action) async {
    switch (action) {
      case 'gitFile':
        await sourceControl(entry.path);
      case 'terminalHere':
        await openTerminal(context,
            project: project, type: 'PROJECT_SHELL', directory: entry.path);
      case 'terminalRun':
        await openTerminal(context,
            project: project,
            type: 'DIRECT_PROCESS',
            directory: directory,
            entrypoint: entry.path);
      case 'select':
        select(entry);
      case 'rename':
        final name = await askText(context, 'Rename',
            initial: entry.name, action: 'Rename');
        if (name == null || name == entry.name || !mounted) return;
        final choice = await conflictChoice(context);
        if (choice == null || !mounted) return;
        await operation('Renaming', 'files.rename',
            {'relativePath': entry.path, 'name': name, 'conflict': choice});
      case 'copy':
      case 'cut':
        setState(() {
          transfer = [entry.path];
          moving = action == 'cut';
        });
      case 'duplicate':
        await operation(
            'Duplicating', 'files.duplicate', {'relativePath': entry.path});
      case 'delete':
        await remove([entry.path]);
      case 'path':
        await Clipboard.setData(ClipboardData(text: entry.path));
        if (mounted)
          ScaffoldMessenger.of(context).showSnackBar(
              const SnackBar(content: Text('Relative path copied')));
      case 'preview':
        await preview(entry);
      case 'export':
      case 'share':
        await export([entry.path],
            zip: entry.directory, share: action == 'share');
      case 'properties':
        if (!mounted) return;
        await showDialog<void>(
          context: context,
          builder: (context) => AlertDialog(
            title: Text(entry.name),
            content: SelectableText(
                '${entry.path}\n${entry.type}\n${entry.bytes ?? '—'} bytes\n${entry.modified?.toLocal() ?? '—'}'),
            actions: [
              TextButton(
                  onPressed: () => Navigator.pop(context),
                  child: const Text('Close'))
            ],
          ),
        );
    }
  }

  List<PopupMenuEntry<String>> actions(FileEntry entry) => [
        if (repository && entry.type == 'file')
          const PopupMenuItem(
              value: 'gitFile', child: Text('File source control')),
        if (entry.directory && entry.type != 'link')
          const PopupMenuItem(
              value: 'terminalHere', child: Text('Open Terminal Here')),
        if (!entry.directory && entry.type == 'file' && isNodeEntry(entry.path))
          const PopupMenuItem(
              value: 'terminalRun', child: Text('Run with Node.js')),
        const PopupMenuItem(value: 'select', child: Text('Select')),
        const PopupMenuItem(value: 'properties', child: Text('Properties')),
        const PopupMenuItem(value: 'path', child: Text('Copy relative path')),
        if (!entry.directory && entry.type == 'file')
          const PopupMenuItem(value: 'preview', child: Text('Preview')),
        if (entry.type != 'link') ...[
          const PopupMenuItem(value: 'export', child: Text('Export')),
          const PopupMenuItem(value: 'share', child: Text('Share')),
        ],
        if (entry.type != 'link' &&
            !entry.path.split('/').contains('node_modules')) ...[
          const PopupMenuItem(value: 'rename', child: Text('Rename')),
          const PopupMenuItem(value: 'copy', child: Text('Copy')),
          const PopupMenuItem(value: 'cut', child: Text('Cut')),
          const PopupMenuItem(value: 'duplicate', child: Text('Duplicate')),
          const PopupMenuItem(value: 'delete', child: Text('Move to trash')),
        ],
      ];

  IconData fileIcon(FileEntry entry) {
    if (entry.directory) return Icons.folder_outlined;
    if (entry.type == 'link') return Icons.link;
    return switch (entry.name.split('.').last.toLowerCase()) {
      'png' || 'jpeg' || 'jpg' || 'webp' => Icons.image_outlined,
      'js' ||
      'mjs' ||
      'cjs' ||
      'ts' ||
      'tsx' ||
      'jsx' ||
      'html' ||
      'css' =>
        Icons.code,
      'zip' || 'gz' => Icons.archive_outlined,
      'json' || 'yml' || 'yaml' || 'toml' => Icons.data_object,
      _ => Icons.description_outlined,
    };
  }

  void showContext(FileEntry entry, Offset point) async {
    final size = MediaQuery.sizeOf(context);
    final action = await showMenu<String>(
      context: context,
      position: RelativeRect.fromLTRB(
          point.dx, point.dy, size.width - point.dx, size.height - point.dy),
      items: actions(entry),
    );
    if (action != null && mounted) await entryAction(entry, action);
  }

  Widget tile(FileEntry entry, bool compactGrid) {
    final checked = selected.contains(entry.path);
    final menu = PopupMenuButton<String>(
      tooltip: 'Actions for ${entry.name}',
      onSelected: (action) => entryAction(entry, action),
      itemBuilder: (_) => actions(entry),
    );
    final details = [
      entry.directory
          ? 'Folder'
          : entry.type == 'link'
              ? 'Link or special file'
              : '${entry.bytes ?? 0} B',
      if (entry.modified != null)
        MaterialLocalizations.of(context)
            .formatShortDate(entry.modified!.toLocal()),
      if (gitBadges[entry.path] case final String badge) badge,
    ].join(' · ');
    return GestureDetector(
      onLongPressStart: (details) => showContext(entry, details.globalPosition),
      child: ListTile(
        selected: checked,
        leading: Icon(checked ? Icons.check_circle : fileIcon(entry)),
        title: Text(entry.name,
            maxLines: compactGrid ? 2 : 1, overflow: TextOverflow.ellipsis),
        subtitle: Text(details, maxLines: 2, overflow: TextOverflow.ellipsis),
        trailing: menu,
        onTap: () => open(entry),
      ),
    );
  }

  Future<void> overflow(String item) async {
    switch (item) {
      case 'git':
        await sourceControl();
      case 'terminalProject':
        await openTerminal(context, project: project, type: 'PROJECT_SHELL');
      case 'terminalHere':
        await openTerminal(context,
            project: project, type: 'PROJECT_SHELL', directory: directory);
      case 'terminalRepl':
        await openTerminal(context,
            project: project, type: 'NODE_REPL', directory: directory);
      case 'import':
        await import();
      case 'export':
        await export([''], zip: true);
      case 'editor':
        await openEditor();
      case 'packages':
        await Navigator.push<void>(
          context,
          MaterialPageRoute(
              builder: (_) => PackageManagerScreen(project: project)),
        );
        if (mounted) await load();
      case 'trash':
        if (!mounted) return;
        await Navigator.push(context,
            MaterialPageRoute(builder: (_) => RecoveryScreen(api: api)));
        await load();
      case 'content':
        if (!mounted) return;
        final match = await Navigator.push<Map<String, dynamic>>(context,
            MaterialPageRoute(builder: (_) => ProjectSearchScreen(api: api)));
        if (match != null && mounted)
          await openEditor(match['path'] as String, match['line'] as int,
              match['column'] as int);
      case 'restart':
        if (!await confirmAction(
            context,
            'Restart server?',
            'An active Quick Tunnel will close and its temporary URL may change.',
            'Restart')) return;
        try {
          await NodeHost.call('server.restart', {'id': api.id});
        } catch (error) {
          if (mounted) setState(() => failure = errorMessage(error));
        }
      case 'hidden':
        setState(() => hidden = !hidden);
        await load();
      case 'dependencies':
        setState(() => dependencies = !dependencies);
        await load();
      case 'direction':
        setState(() => ascending = !ascending);
        await load();
      case 'grid':
        setState(() => grid = !grid);
      default:
        setState(() => sort = item);
        await load();
    }
  }

  @override
  void dispose() {
    events?.cancel();
    delay?.cancel();
    query.dispose();
    scroll.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final parts = directory.isEmpty ? <String>[] : directory.split('/');
    return Scaffold(
      appBar: AppBar(
        title: Text(selected.isEmpty ? 'Files' : '${selected.length} selected'),
        actions: [
          IconButton(
              tooltip: filtering ? 'Close filename filter' : 'Filter filenames',
              icon: Icon(filtering ? Icons.close : Icons.search),
              onPressed: () {
                setState(() {
                  filtering = !filtering;
                  if (!filtering) query.clear();
                });
                load();
              }),
          IconButton(
              tooltip: 'Refresh files',
              onPressed: load,
              icon: const Icon(Icons.refresh)),
          PopupMenuButton<String>(
            tooltip: 'File manager actions',
            onSelected: overflow,
            itemBuilder: (_) => [
              const PopupMenuItem(
                  value: 'terminalHere', child: Text('Open Terminal Here')),
              if (directory.isNotEmpty)
                const PopupMenuItem(
                    value: 'terminalProject',
                    child: Text('Open Project Terminal')),
              const PopupMenuItem(
                  value: 'terminalRepl', child: Text('Open Node REPL')),
              const PopupMenuDivider(),
              const PopupMenuItem(value: 'import', child: Text('Import')),
              const PopupMenuItem(
                  value: 'export', child: Text('Export project source')),
              const PopupMenuItem(
                  value: 'editor', child: Text('Open editor and recent files')),
              const PopupMenuItem(
                  value: 'content', child: Text('Search project content')),
              const PopupMenuItem(
                  value: 'packages', child: Text('Package manager')),
              const PopupMenuItem(value: 'git', child: Text('Source Control')),
              const PopupMenuItem(value: 'trash', child: Text('Project trash')),
              if (!{'STOPPED', 'FAILED'}.contains(project['state']))
                const PopupMenuItem(
                    value: 'restart', child: Text('Restart server')),
              const PopupMenuDivider(),
              CheckedPopupMenuItem(
                  value: 'hidden',
                  checked: hidden,
                  child: const Text('Hidden files')),
              CheckedPopupMenuItem(
                  value: 'dependencies',
                  checked: dependencies,
                  child: const Text('Show dependencies (read-only)')),
              CheckedPopupMenuItem(
                  value: 'grid',
                  checked: grid,
                  child: const Text('Grid layout')),
              CheckedPopupMenuItem(
                  value: 'direction',
                  checked: !ascending,
                  child: const Text('Descending order')),
              for (final key in const ['name', 'size', 'type', 'modified'])
                CheckedPopupMenuItem(
                    value: key,
                    checked: sort == key,
                    child: Text('Sort by $key')),
            ],
          ),
        ],
      ),
      body: Column(
        children: [
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 4),
            child: Row(
              children: [
                Expanded(
                    child: Text('${project['name']}',
                        overflow: TextOverflow.ellipsis,
                        style: theme.textTheme.titleMedium)),
                const SizedBox(width: 8),
                Flexible(
                    child: Text(readableState(project['state']),
                        textAlign: TextAlign.end)),
              ],
            ),
          ),
          SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            padding: const EdgeInsets.symmetric(horizontal: 8),
            child: Row(
              children: [
                if (parts.isNotEmpty)
                  IconButton(
                      tooltip: 'Parent folder',
                      onPressed: () =>
                          navigate(parts.take(parts.length - 1).join('/')),
                      icon: const Icon(Icons.arrow_upward)),
                TextButton(
                    onPressed: () => navigate(''),
                    child: const Text('Project root')),
                for (var i = 0; i < parts.length; i++) ...[
                  const Icon(Icons.chevron_right, size: 16),
                  TextButton(
                      onPressed: () => navigate(parts.take(i + 1).join('/')),
                      child: Text(parts[i])),
                ],
              ],
            ),
          ),
          if (filtering)
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16),
              child: TextField(
                autofocus: true,
                controller: query,
                decoration:
                    const InputDecoration(labelText: 'Filter filenames'),
                onChanged: (_) {
                  delay?.cancel();
                  delay = Timer(const Duration(milliseconds: 220), load);
                },
              ),
            ),
          if (selected.isNotEmpty)
            Wrap(
              children: [
                IconButton(
                    tooltip: 'Clear selection',
                    onPressed: () => setState(selected.clear),
                    icon: const Icon(Icons.close)),
                IconButton(
                    tooltip: 'Copy selected',
                    onPressed: () => cutOrCopy(selected.toList(), false),
                    icon: const Icon(Icons.copy)),
                IconButton(
                    tooltip: 'Move selected',
                    onPressed: () => cutOrCopy(selected.toList(), true),
                    icon: const Icon(Icons.drive_file_move_outline)),
                IconButton(
                    tooltip: 'Export selected ZIP',
                    onPressed: () => export(selected.toList(), zip: true),
                    icon: const Icon(Icons.download_outlined)),
                IconButton(
                    tooltip: 'Trash selected',
                    onPressed: () => remove(selected.toList()),
                    icon: const Icon(Icons.delete_outline)),
              ],
            ),
          if (jobId != null)
            ListTile(
              title: Text(jobLabel ?? 'Working'),
              subtitle: Text(
                  '${progress?['entries'] ?? 0} items checked · ${progress?['bytes'] ?? 0} bytes'),
              trailing: TextButton(
                  onPressed: () => api.call('files.cancel', {'jobId': jobId}),
                  child: const Text('Cancel')),
            ),
          if (loading || jobId != null)
            const LinearProgressIndicator(
                semanticsLabel: 'File operation in progress'),
          if (failure != null)
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12),
              child: ErrorNotice(failure!, retry: load),
            ),
          Expanded(
            child: entries.isEmpty
                ? Center(
                    child: Text(loading
                        ? 'Loading files…'
                        : failure != null
                            ? 'Directory unavailable'
                            : query.text.isEmpty
                                ? 'This folder is empty'
                                : 'No matching filenames'))
                : grid
                    ? GridView.builder(
                        controller: scroll,
                        padding: const EdgeInsets.only(bottom: 84),
                        gridDelegate:
                            const SliverGridDelegateWithMaxCrossAxisExtent(
                                maxCrossAxisExtent: 430, mainAxisExtent: 110),
                        itemCount: entries.length,
                        itemBuilder: (_, index) => tile(entries[index], true),
                      )
                    : ListView.builder(
                        controller: scroll,
                        padding: const EdgeInsets.only(bottom: 84),
                        itemCount: entries.length + (more ? 1 : 0),
                        itemBuilder: (_, index) => index == entries.length
                            ? Center(
                                child: TextButton(
                                    onPressed: loading
                                        ? null
                                        : () => load(append: true),
                                    child: const Text('Load more')))
                            : tile(entries[index], false),
                      ),
          ),
        ],
      ),
      bottomNavigationBar: SafeArea(
        top: false,
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 4),
          child: Wrap(
            spacing: 8,
            children: [
              FilledButton.tonalIcon(
                  onPressed: jobId == null ? () => create(false) : null,
                  icon: const Icon(Icons.note_add_outlined),
                  label: const Text('New file')),
              OutlinedButton.icon(
                  onPressed: jobId == null ? () => create(true) : null,
                  icon: const Icon(Icons.create_new_folder_outlined),
                  label: const Text('New folder')),
              if (transfer != null)
                TextButton.icon(
                    onPressed: jobId == null ? paste : null,
                    icon: const Icon(Icons.content_paste),
                    label: const Text('Paste here')),
            ],
          ),
        ),
      ),
    );
  }
}
