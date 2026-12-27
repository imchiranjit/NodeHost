import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:re_editor/re_editor.dart';

import '../../core/ui.dart';
import '../../platform.dart';
import '../terminal/terminal_screen.dart';
import '../source_control/git_api.dart';
import '../source_control/source_control_screen.dart';
import '../project_files/file_dialogs.dart';
import '../project_files/file_preview.dart';
import '../project_files/file_recovery.dart';
import '../project_files/files_api.dart';
import 'editor_document.dart';

class SourceEditorScreen extends StatefulWidget {
  const SourceEditorScreen({
    super.key,
    required this.project,
    this.initialPath,
    this.initialLine,
    this.initialColumn,
  });
  final Map<String, dynamic> project;
  final String? initialPath;
  final int? initialLine, initialColumn;

  @override
  State<SourceEditorScreen> createState() => _SourceEditorScreenState();
}

class _SourceEditorScreenState extends State<SourceEditorScreen>
    with WidgetsBindingObserver {
  late final api = ProjectFilesApi(widget.project['id'] as String);
  late Map<String, dynamic> project = widget.project;
  final tabs = <EditorDocument>[];
  final recent = <Map<String, dynamic>>[];
  EditorDocument? active;
  Timer? sessionTimer, diskTimer, gitTimer;
  late final git = GitApi(api.id);
  String? gitBranch;
  bool gitModified = false;
  int gitRequest = 0;
  StreamSubscription<Map<String, dynamic>>? events;
  final eventCursor = NodeHostEventCursor();
  bool loading = true,
      wrap = false,
      numbers = true,
      autosave = false,
      retain = true,
      accessory = true;
  bool leaving = false, allowPop = false, checkingDisk = false;
  int tabWidth = 2, editLimit = 512 * 1024, versionCount = 100, trashMiB = 256;
  double font = 14;
  String? error;
  String restartMode = 'DISABLED';
  bool watchSuspended = false;
  String? restartReason;
  bool get running => !{'STOPPED', 'FAILED'}.contains(project['state']);

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    events = NodeHost.events.listen(onEvent, onError: (_) {});
    diskTimer = Timer.periodic(const Duration(seconds: 5), (_) => checkDisk());
    initialize();
  }

  Future<void> initialize() async {
    try {
      final state = await api.map('editor.session.load');
      if (!mounted) return;
      final prefs = NodeHost.map(state['preferences'] ?? {});
      font = ((prefs['fontSize'] as int?) ?? 14).clamp(10, 28).toDouble();
      wrap = prefs['wrap'] == true;
      numbers = prefs['lineNumbers'] != false;
      autosave = prefs['autosave'] == true;
      retain = prefs['retainVersions'] != false;
      editLimit =
          ((prefs['editLimit'] as int?) ?? editLimit).clamp(65536, 2097152);
      tabWidth = ((prefs['tabWidth'] as int?) ?? 2).clamp(2, 8);
      recent.addAll(NodeHost.maps(state['recent'] ?? []));
      final remembered = NodeHost.maps(state['tabs'] ?? []);
      final path = widget.initialPath ??
          state['active'] as String? ??
          remembered.firstOrNull?['path'] as String?;
      for (final row in remembered.take(path == null ? 8 : 7)) {
        final previous = row['path'] as String?;
        if (previous == null || previous == path || !mounted) continue;
        await open(previous,
            line: row['line'] as int?,
            column: row['column'] as int?,
            vertical: (row['scroll'] as num?)?.toDouble(),
            horizontal: (row['horizontal'] as num?)?.toDouble(),
            activate: false,
            silent: true);
      }
      if (path != null && mounted) {
        final row =
            remembered.where((item) => item['path'] == path).firstOrNull;
        final line = widget.initialLine;
        await open(path,
            line: line == null ? (row?['line'] as int?) : line - 1,
            column: line == null
                ? (row?['column'] as int?)
                : (widget.initialColumn ?? 1) - 1,
            vertical:
                line == null ? (row?['scroll'] as num?)?.toDouble() : null,
            horizontal:
                line == null ? (row?['horizontal'] as num?)?.toDouble() : null);
      }
      if (mounted && active == null && tabs.isNotEmpty) select(tabs.last);
      await settings();
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => loading = false);
    }
  }

  Future<void> settings(
      [String? mode, Map<String, dynamic> limits = const {}]) async {
    final value = await api.map(
        'files.settings', {if (mode != null) 'restartMode': mode, ...limits});
    if (mounted)
      setState(() {
        restartMode = value['restartMode'] as String;
        versionCount = value['versionCount'] as int? ?? 100;
        trashMiB = value['trashMiB'] as int? ?? 256;
        watchSuspended = value['watchSuspended'] == true;
        restartReason = value['reason'] as String?;
      });
  }

  void onEvent(Map<String, dynamic> event) {
    final type = '${event['type']}';
    final reconcile = eventCursor.needsSnapshot(event);
    if (event['projectId'] != api.id && !reconcile) return;
    if (reconcile ||
        const {
          'file.modified',
          'file.deleted',
          'file.moved',
          'file.renamed',
          'git.statusChanged'
        }.contains(type)) {
      final payload = NodeHost.map(event['payload'] ?? {});
      final paths =
          (payload['paths'] as List?)?.whereType<String>().toList() ?? [];
      checkDisk(
          paths: paths,
          all: payload['truncated'] == true ||
              reconcile ||
              type == 'git.statusChanged');
    }
    if (reconcile ||
        type == 'git.repositoryChanged' ||
        type == 'git.statusChanged' ||
        type == 'file.modified' ||
        type == 'file.deleted' ||
        type == 'file.renamed') {
      gitTimer?.cancel();
      gitTimer = Timer(const Duration(milliseconds: 300), refreshGit);
    }
    if (type.startsWith('server.') || type == 'dependency.invalidated')
      refreshProject();
    if (type == 'file.restart' || type == 'file.warning' || reconcile) {
      unawaited(settings().catchError((Object _) {}));
    }
  }

  Future<void> refreshGit() async {
    final ticket = ++gitRequest;
    final path = active?.path;
    try {
      final state = await git.read('status', {if (path != null) 'path': path});
      if (!mounted || ticket != gitRequest) return;
      setState(() {
        gitBranch = state['initialized'] == true
            ? state['branch'] as String? ?? 'Detached HEAD'
            : null;
        gitModified = path != null && (state['count'] as int? ?? 0) > 0;
      });
    } catch (_) {
      if (mounted && ticket == gitRequest)
        setState(() {
          gitBranch = null;
          gitModified = false;
        });
    }
  }

  Future<void> sourceControl({required bool file}) async {
    for (final doc in tabs) {
      if (!await flushDraft(doc)) {
        if (mounted)
          setState(
              () => error = 'Save the editor drafts before changing branches.');
        return;
      }
    }
    if (!mounted) return;
    await gitPage<void>(
        context,
        SourceControlScreen(
            project: project, path: file ? active?.path : null));
    if (mounted) {
      await checkDisk();
      await refreshGit();
    }
  }

  Future<void> refreshProject() async {
    try {
      final list = await NodeHost.projects();
      final found = list.where((row) => row['id'] == api.id).firstOrNull;
      if (mounted && found != null) setState(() => project = found);
    } catch (_) {}
  }

  Future<void> checkDisk(
      {List<String> paths = const [], bool all = false}) async {
    if (!mounted || checkingDisk) return;
    checkingDisk = true;
    try {
      final candidates = all
          ? tabs.toList()
          : paths.isEmpty
              ? [if (active != null) active!]
              : tabs
                  .where((doc) => paths.any((path) =>
                      doc.path == path || doc.path.startsWith('$path/')))
                  .toList();
      for (final doc in candidates) {
        if (doc.saving) continue;
        try {
          final disk = await api.call('files.revision',
              {'relativePath': doc.path, 'editLimit': editLimit});
          if (mounted && tabs.contains(doc))
            setState(() {
              doc.external = disk != doc.revision;
              doc.missing = false;
            });
        } catch (failure) {
          if (mounted &&
              tabs.contains(doc) &&
              failure is PlatformException &&
              {
                'FILE_NOT_FOUND',
                'SYMLINK_UNSUPPORTED',
                'FILE_TOO_LARGE',
                'PATH_OUTSIDE_PROJECT'
              }.contains(failure.code)) {
            setState(() {
              doc.external = true;
              doc.missing = failure.code == 'FILE_NOT_FOUND';
            });
          }
        }
      }
    } finally {
      checkingDisk = false;
    }
  }

  Future<void> open(String path,
      {int? line,
      int? column,
      double? vertical,
      double? horizontal,
      bool activate = true,
      bool silent = false}) async {
    final existing = tabs.where((doc) => doc.path == path).firstOrNull;
    if (existing != null) {
      select(existing, line: line, column: column);
      return;
    }
    if (tabs.length >= 8) {
      setState(() => error =
          'Close a tab before opening another. The editor holds up to eight documents.');
      return;
    }
    try {
      final disk = await api.map(
          'files.readText', {'relativePath': path, 'editLimit': editLimit});
      final body = disk['content'] as String;
      final revision = disk['revision'] as String;
      final writable = disk['editable'] == true;
      final pending = writable
          ? await api.call('editor.draft.read', {'relativePath': path})
          : null;
      if (!mounted) return;
      final draft = pending == null ? null : NodeHost.map(pending);
      final doc = EditorDocument(
          path,
          draft?['revision'] as String? ?? revision,
          body,
          draft?['content'] as String? ?? body,
          writable,
          tabWidth);
      doc.recovered = draft != null && doc.content != body;
      doc.dirty = doc.recovered;
      doc.external = revision != doc.revision;
      doc.vertical = vertical ?? 0;
      doc.horizontal = horizontal ?? 0;
      attach(doc);
      setState(() {
        tabs.add(doc);
        error = null;
      });
      if (line != null) doc.go(line, column ?? 0);
      if (activate)
        select(doc, line: vertical == null ? line : null, column: column);
    } catch (failure) {
      final previewable = failure is PlatformException &&
          {
            'FILE_BINARY',
            'FILE_ENCODING_UNSUPPORTED',
            'FILE_TOO_LARGE',
            'SYMLINK_UNSUPPORTED'
          }.contains(failure.code);
      if (mounted && previewable && !silent) {
        unawaited(Navigator.push(
            context,
            MaterialPageRoute(
                builder: (_) => FilePreviewScreen(api: api, path: path))));
      } else if (mounted) {
        // Deleted source can have a surviving draft. Recover it as a new file.
        try {
          final value =
              await api.call('editor.draft.read', {'relativePath': path});
          if (value != null && mounted) {
            final draft = NodeHost.map(value);
            final doc = EditorDocument(path, draft['revision'] as String, '',
                draft['content'] as String, true, tabWidth)
              ..dirty = true
              ..recovered = true
              ..external = true
              ..missing = true;
            attach(doc);
            setState(() => tabs.add(doc));
            if (line != null) doc.go(line, column ?? 0);
            if (activate) select(doc, line: line, column: column);
            return;
          }
        } catch (_) {}
        if (mounted && !silent) setState(() => error = errorMessage(failure));
      }
    }
  }

  void attach(EditorDocument doc) {
    doc.editing.addListener(() {
      if (!mounted) return;
      final lines = doc.editing.codeLines;
      if (!identical(lines, doc.savedLines)) {
        doc.savedLines = lines;
        doc.edits++;
        if (doc.edits >= (doc.baseline.length > 128 * 1024 ? 24 : 100)) {
          doc.edits = 0;
          scheduleMicrotask(() {
            if (mounted && tabs.contains(doc)) doc.editing.clearHistory();
          });
        }
        setState(() => doc.dirty = true);
        doc.draftTimer?.cancel();
        doc.draftTimer = Timer(const Duration(milliseconds: 450),
            () => flushDraft(doc, allowAutosave: true));
      }
      scheduleSession();
    });
  }

  void select(EditorDocument doc, {int? line, int? column}) {
    active?.rememberScroll();
    setState(() {
      active = doc;
      error = null;
    });
    unawaited(refreshGit());
    recent.removeWhere((row) => row['path'] == doc.path);
    recent.insert(0, doc.session);
    if (recent.length > 30) recent.removeLast();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || active != doc) return;
      if (line != null) doc.go(line, column ?? 0);
      if (line == null && doc.scroll.verticalScroller.hasClients) {
        final position = doc.scroll.verticalScroller.position;
        doc.scroll.verticalScroller
            .jumpTo(doc.vertical.clamp(0, position.maxScrollExtent));
      }
      if (line == null && doc.scroll.horizontalScroller.hasClients) {
        final position = doc.scroll.horizontalScroller.position;
        doc.scroll.horizontalScroller
            .jumpTo(doc.horizontal.clamp(0, position.maxScrollExtent));
      }
    });
    scheduleSession();
    unawaited(checkDisk());
  }

  void scheduleSession() {
    sessionTimer?.cancel();
    sessionTimer = Timer(const Duration(milliseconds: 650), persistSession);
  }

  Future<void> persistSession() async {
    try {
      await api.call('editor.session.save', {
        'tabs': tabs.map((doc) => doc.session).toList(),
        'recent': recent
            .map((row) =>
                tabs
                    .where((doc) => doc.path == row['path'])
                    .firstOrNull
                    ?.session ??
                row)
            .toList(),
        'active': active?.path,
        'preferences': {
          'fontSize': font.round(),
          'wrap': wrap,
          'lineNumbers': numbers,
          'tabWidth': tabWidth,
          'editLimit': editLimit,
          'autosave': autosave,
          'retainVersions': retain
        },
      });
    } catch (failure) {
      if (mounted && !leaving) setState(() => error = errorMessage(failure));
    }
  }

  Future<bool> flushDraft(EditorDocument doc,
      {bool allowAutosave = false}) async {
    doc.draftTimer?.cancel();
    if (!doc.dirty || !doc.editable) return true;
    final content = doc.content;
    try {
      if (content == doc.baseline) {
        await api.call('editor.draft.delete', {'relativePath': doc.path});
        if (mounted && content == doc.content)
          setState(() {
            doc.dirty = false;
            doc.recovered = false;
          });
        return true;
      }
      await api.call('editor.draft.write', {
        'relativePath': doc.path,
        'content': content,
        'expectedRevision': doc.revision,
      });
      if (allowAutosave &&
          autosave &&
          !doc.external &&
          !doc.recovered &&
          !ProjectFilesApi.manifest(doc.path) &&
          mounted) {
        await save(doc, quiet: true);
      }
      return true;
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
      return false;
    }
  }

  Future<bool> save(EditorDocument doc,
      {bool restart = false,
      bool overwrite = false,
      bool quiet = false}) async {
    if (!doc.editable || doc.saving) return false;
    if (doc.missing) {
      if (!quiet) await conflict(doc);
      return false;
    }
    if (!doc.dirty && !restart) return true;
    if (ProjectFilesApi.manifest(doc.path) &&
        !await confirmAction(
            context,
            'Save dependency configuration?',
            'This can invalidate installed dependencies and change available npm scripts.',
            'Save')) return false;
    if (!mounted) return false;
    if (restart &&
        running &&
        !await confirmAction(
            context,
            'Save and restart?',
            'An active Quick Tunnel will close and its temporary URL may change.',
            'Save and restart')) return false;
    if (!mounted) return false;
    final content = doc.content;
    setState(() {
      doc.saving = true;
      error = null;
    });
    try {
      final result = await api.map('files.writeText', {
        'relativePath': doc.path,
        'content': content,
        'expectedRevision': doc.revision,
        'restartAfterSave': restart,
        'overwrite': overwrite,
        'editLimit': editLimit,
        'retainVersions': retain,
      });
      if (!mounted) return false;
      setState(() {
        doc.revision = result['revision'] as String;
        doc.baseline = content;
        doc.dirty = doc.content != content;
        doc.recovered = false;
        doc.external = false;
      });
      if (doc.dirty) {
        await flushDraft(doc);
      } else {
        await api.call('editor.draft.delete', {'relativePath': doc.path});
      }
      if (!quiet && mounted) {
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(
            content: Text(restart
                ? 'Saved. Restart requested for the running server.'
                : 'Saved ${doc.name}')));
      }
      return true;
    } catch (failure) {
      if (mounted) {
        final fileConflict = ProjectFilesApi.hasCode(failure, 'FILE_CONFLICT');
        final missing = ProjectFilesApi.hasCode(failure, 'FILE_NOT_FOUND');
        setState(() {
          error = errorMessage(failure);
          doc.external |= fileConflict || missing;
          doc.missing |= missing;
        });
        if ((fileConflict || missing) && !quiet) {
          doc.saving = false;
          await conflict(doc);
        }
      }
      return false;
    } finally {
      if (mounted && tabs.contains(doc)) setState(() => doc.saving = false);
    }
  }

  Future<void> conflict(EditorDocument doc) async {
    final choice = await showDialog<String>(
      context: context,
      builder: (context) => SimpleDialog(
        title: Text(
            doc.missing ? 'Source file is missing' : 'Source changed on disk'),
        children: [
          if (!doc.missing) ...[
            SimpleDialogOption(
                onPressed: () => Navigator.pop(context, 'diff'),
                child: const Text('View differences')),
            SimpleDialogOption(
                onPressed: () => Navigator.pop(context, 'reload'),
                child: const Text('Reload disk version')),
            SimpleDialogOption(
                onPressed: () => Navigator.pop(context, 'overwrite'),
                child: const Text('Explicitly overwrite')),
          ],
          SimpleDialogOption(
              onPressed: () => Navigator.pop(context, 'new'),
              child: const Text('Save as a new file')),
          SimpleDialogOption(
              onPressed: () => Navigator.pop(context),
              child: const Text('Cancel')),
        ],
      ),
    );
    if (!mounted) return;
    if (choice == 'new') {
      final name = await askText(context, 'Save as a new file',
          initial: 'copy-${doc.name}', action: 'Save as');
      if (name == null || !mounted) return;
      final index = doc.path.lastIndexOf('/');
      final path = ProjectFilesApi.join(
          index < 0 ? '' : doc.path.substring(0, index), name);
      try {
        await api.call(
            'files.create', {'relativePath': path, 'content': doc.content});
        await open(path);
      } catch (failure) {
        if (mounted) setState(() => error = errorMessage(failure));
      }
    } else if (choice == 'reload') {
      if (doc.dirty &&
          !await confirmAction(
              context,
              'Reload disk version?',
              'Unsaved changes in this tab will be discarded.',
              'Reload')) return;
      if (!mounted) return;
      await close([doc], discard: true);
      await open(doc.path);
    } else if (choice == 'overwrite') {
      if (await confirmAction(
              context,
              'Overwrite disk version?',
              'The current editor contents will replace the file on disk.',
              'Overwrite') &&
          mounted) {
        await save(doc, overwrite: true, quiet: true);
      }
    } else if (choice == 'diff') {
      try {
        final disk = await api.map('files.readText',
            {'relativePath': doc.path, 'editLimit': editLimit});
        if (mounted)
          await Navigator.push(
              context,
              MaterialPageRoute(
                  builder: (_) => FileDiffScreen(
                        path: doc.path,
                        previous: disk['content'] as String,
                        current: doc.content,
                        previousLabel: 'Current disk version',
                        currentLabel: 'Editor',
                      )));
      } catch (failure) {
        if (mounted) setState(() => error = errorMessage(failure));
      }
    }
  }

  Future<void> close(List<EditorDocument> documents,
      {bool discard = false}) async {
    if (documents.any((doc) => doc.saving)) return;
    if (!discard && documents.any((doc) => doc.dirty)) {
      discard = await confirmAction(
          context,
          'Discard unsaved changes?',
          'Closing these tabs will discard their unsaved drafts.',
          'Discard and close');
      if (!discard || !mounted) return;
    }
    for (final doc in documents) {
      doc.draftTimer?.cancel();
      try {
        if (discard && doc.editable)
          await api.call('editor.draft.delete', {'relativePath': doc.path});
      } catch (failure) {
        if (mounted) setState(() => error = errorMessage(failure));
        return;
      }
    }
    if (!mounted) return;
    setState(() {
      tabs.removeWhere(documents.contains);
      if (documents.contains(active)) active = tabs.lastOrNull;
    });
    WidgetsBinding.instance.addPostFrameCallback((_) {
      for (final doc in documents) {
        doc.dispose();
      }
    });
    scheduleSession();
  }

  Future<void> exit() async {
    if (leaving || tabs.any((doc) => doc.saving)) return;
    leaving = true;
    for (final doc in tabs) {
      if (!await flushDraft(doc)) {
        if (!mounted) return;
        if (!await confirmAction(
            context,
            'Leave editor?',
            'Some drafts could not be saved and may be lost.',
            'Leave editor')) {
          leaving = false;
          return;
        }
        break;
      }
    }
    await persistSession();
    if (!mounted) return;
    setState(() => allowPop = true);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) Navigator.pop(context);
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.inactive ||
        state == AppLifecycleState.paused) {
      for (final doc in tabs) {
        unawaited(flushDraft(doc));
      }
      unawaited(persistSession());
    } else if (state == AppLifecycleState.resumed) {
      unawaited(checkDisk(all: true));
    }
  }

  Future<void> recentFiles() async {
    final row = await showModalBottomSheet<Map<String, dynamic>>(
      context: context,
      builder: (context) => SafeArea(
        child: ListView.builder(
          itemCount: recent.length + 1,
          itemBuilder: (_, index) => index == 0
              ? ListTile(
                  title:
                      Text(recent.isEmpty ? 'No recent files' : 'Recent files'))
              : ListTile(
                  leading: const Icon(Icons.description_outlined),
                  title: Text('${recent[index - 1]['path']}'),
                  onTap: () => Navigator.pop(context, recent[index - 1]),
                ),
        ),
      ),
    );
    if (row == null || !mounted) return;
    await open(row['path'] as String,
        line: row['line'] as int?,
        column: row['column'] as int?,
        vertical: (row['scroll'] as num?)?.toDouble(),
        horizontal: (row['horizontal'] as num?)?.toDouble());
  }

  Future<void> validate(EditorDocument doc) async {
    try {
      final result = await api.map('editor.validate',
          {'relativePath': doc.path, 'content': doc.content});
      if (mounted && tabs.contains(doc))
        setState(() {
          doc.diagnostic = result['ok'] == true
              ? 'Syntax check passed'
              : '${result['message']}';
        });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> format(EditorDocument doc) async {
    try {
      // Dart's JSON parser rejects malformed JSON before native formatting.
      jsonDecode(doc.content.replaceFirst(RegExp(r'^\uFEFF'), ''));
      final result = await api.call('editor.format',
          {'relativePath': doc.path, 'content': doc.content}) as String;
      if (mounted && tabs.contains(doc)) {
        doc.editing.selectAll();
        doc.editing.replaceSelection(result);
      }
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> preferences() async {
    await showDialog<void>(
      context: context,
      builder: (context) => StatefulBuilder(
        builder: (context, update) => AlertDialog(
          title: const Text('Editor preferences'),
          scrollable: true,
          content: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              SwitchListTile(
                  title: const Text('Word wrap'),
                  value: wrap,
                  onChanged: (value) {
                    setState(() => wrap = value);
                    update(() {});
                  }),
              SwitchListTile(
                  title: const Text('Line numbers'),
                  value: numbers,
                  onChanged: (value) {
                    setState(() => numbers = value);
                    update(() {});
                  }),
              SwitchListTile(
                  title: const Text('Coding keys'),
                  value: accessory,
                  onChanged: (value) {
                    setState(() => accessory = value);
                    update(() {});
                  }),
              SwitchListTile(
                  title: const Text('Autosave to source'),
                  value: autosave,
                  onChanged: (value) {
                    setState(() => autosave = value);
                    update(() {});
                  }),
              SwitchListTile(
                  title: const Text('Keep previous versions on save'),
                  value: retain,
                  onChanged: (value) {
                    setState(() => retain = value);
                    update(() {});
                  }),
              DropdownButtonFormField<int>(
                initialValue: tabWidth,
                decoration: const InputDecoration(
                    labelText: 'Tab width for newly opened files'),
                items: [
                  for (final width in [2, 4, 8])
                    DropdownMenuItem(value: width, child: Text('$width spaces'))
                ],
                onChanged: (value) {
                  if (value != null) setState(() => tabWidth = value);
                },
              ),
              DropdownButtonFormField<int>(
                initialValue: editLimit,
                decoration:
                    const InputDecoration(labelText: 'Maximum editable size'),
                items: [
                  for (final size in [256, 512, 1024, 2048])
                    DropdownMenuItem(
                        value: size * 1024, child: Text('$size KiB'))
                ],
                onChanged: (value) {
                  if (value != null) setState(() => editLimit = value);
                },
              ),
              DropdownButtonFormField<int>(
                initialValue:
                    [10, 30, 100].contains(versionCount) ? versionCount : 100,
                decoration: const InputDecoration(
                    labelText: 'Previous versions per project'),
                items: [
                  for (final count in [10, 30, 100])
                    DropdownMenuItem(value: count, child: Text('$count'))
                ],
                onChanged: (value) {
                  if (value != null)
                    unawaited(updateRetention(
                        context, update, {'versionCount': value}));
                },
              ),
              DropdownButtonFormField<int>(
                initialValue:
                    [32, 128, 256].contains(trashMiB) ? trashMiB : 256,
                decoration:
                    const InputDecoration(labelText: 'Project trash storage'),
                items: [
                  for (final size in [32, 128, 256])
                    DropdownMenuItem(value: size, child: Text('$size MiB'))
                ],
                onChanged: (value) {
                  if (value != null)
                    unawaited(
                        updateRetention(context, update, {'trashMiB': value}));
                },
              ),
              DropdownButtonFormField<String>(
                initialValue: restartMode,
                decoration:
                    const InputDecoration(labelText: 'Restart running server'),
                items: const [
                  DropdownMenuItem(
                      value: 'DISABLED', child: Text('Manual only')),
                  DropdownMenuItem(value: 'ON_SAVE', child: Text('On save')),
                  DropdownMenuItem(
                      value: 'WATCH_PROJECT', child: Text('Watch project')),
                ],
                onChanged: (value) async {
                  if (value == null) return;
                  if (value != 'DISABLED' &&
                      !await confirmAction(
                          context,
                          'Enable automatic restart?',
                          'Restarts can close an active Quick Tunnel and change its temporary URL.',
                          'Enable')) return;
                  try {
                    await settings(value);
                  } catch (failure) {
                    if (mounted) setState(() => error = errorMessage(failure));
                  }
                  if (context.mounted) update(() {});
                },
              ),
              if (watchSuspended)
                const Text(
                    'Project watching is paused. Select Watch project to resume.'),
            ],
          ),
          actions: [
            TextButton(
                onPressed: () => Navigator.pop(context),
                child: const Text('Done'))
          ],
        ),
      ),
    );
    scheduleSession();
  }

  Future<void> updateRetention(BuildContext dialog, StateSetter update,
      Map<String, dynamic> values) async {
    try {
      await settings(null, values);
      if (dialog.mounted) update(() {});
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  String parentDirectory(String path) {
    final separator = path.lastIndexOf('/');
    return separator < 0 ? '' : path.substring(0, separator);
  }

  Future<void> runWithNode(EditorDocument doc) async {
    if (doc.dirty) {
      final choice = await showDialog<String>(
        context: context,
        builder: (context) => AlertDialog(
          title: const Text('Run JavaScript file'),
          content: const Text('This file has unsaved changes.'),
          actions: [
            TextButton(
                onPressed: () => Navigator.pop(context),
                child: const Text('Cancel')),
            TextButton(
                onPressed: () => Navigator.pop(context, 'last'),
                child: const Text('Run Last Saved Version')),
            FilledButton(
                onPressed: () => Navigator.pop(context, 'save'),
                child: const Text('Save and Run')),
          ],
        ),
      );
      if (!mounted || choice == null || !tabs.contains(doc)) return;
      if (choice == 'save' && !await save(doc)) return;
    }
    if (!mounted) return;
    await openTerminal(context,
        project: project,
        type: 'DIRECT_PROCESS',
        directory: parentDirectory(doc.path),
        entrypoint: doc.path);
    if (mounted) await checkDisk();
  }

  Future<void> editorAction(String action) async {
    final doc = active;
    if (action == 'open') {
      final path = doc?.path ?? '';
      final end = path.lastIndexOf('/');
      final chosen = await chooseProjectFile(
          context, api, end < 0 ? '' : path.substring(0, end));
      if (chosen != null && mounted) await open(chosen);
      return;
    }
    if (action == 'preferences') {
      await preferences();
      return;
    }
    if (action == 'recent') {
      await recentFiles();
      return;
    }
    if (action == 'terminal') {
      await openTerminal(context, project: project, type: 'PROJECT_SHELL');
      return;
    }
    if (action == 'terminalSessions') {
      await openTerminal(context, project: project);
      return;
    }
    if (action == 'terminalNpm') {
      await chooseTerminalNpm(context, project);
      return;
    }
    if (doc == null) return;
    switch (action) {
      case 'git':
        await sourceControl(file: false);
      case 'gitFile':
        await sourceControl(file: true);
      case 'terminalHere':
        await openTerminal(context,
            project: project,
            type: 'PROJECT_SHELL',
            directory: parentDirectory(doc.path));
      case 'terminalRun':
        await runWithNode(doc);
      case 'restart':
        await save(doc, restart: true);
      case 'validate':
        await validate(doc);
      case 'format':
        await format(doc);
      case 'history':
        await Navigator.push(
            context,
            MaterialPageRoute(
                builder: (_) => RecoveryScreen(
                    api: api, path: doc.path, current: doc.content)));
        await checkDisk();
      case 'bracket':
        if (!doc.jumpToMatchingBracket()) {
          ScaffoldMessenger.of(context).showSnackBar(const SnackBar(
              content: Text('No matching bracket found near the cursor.')));
        }
      case 'line':
        final value = await askText(context, 'Go to line',
            label: 'Line number', action: 'Go');
        final line = int.tryParse(value ?? '');
        if (line != null && mounted && tabs.contains(doc)) doc.go(line - 1, 0);
      case 'larger':
        setState(() => font = (font + 1).clamp(10, 28));
        scheduleSession();
      case 'smaller':
        setState(() => font = (font - 1).clamp(10, 28));
        scheduleSession();
      case 'wrap':
        setState(() => wrap = !wrap);
        scheduleSession();
      case 'numbers':
        setState(() => numbers = !numbers);
        scheduleSession();
      case 'others':
        await close(tabs.where((item) => item != doc).toList());
      case 'all':
        await close(tabs.toList());
      case 'replace':
        await find(doc, replaceMode: true);
    }
  }

  Future<void> find(EditorDocument doc, {bool replaceMode = false}) =>
      showDialog<void>(
          context: context,
          builder: (_) => _SearchDialog(
              doc: doc, replaceMode: replaceMode, limit: editLimit));

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    events?.cancel();
    sessionTimer?.cancel();
    diskTimer?.cancel();
    gitTimer?.cancel();
    for (final doc in tabs) {
      doc.dispose();
    }
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final doc = active;
    return PopScope(
      canPop: allowPop,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) exit();
      },
      child: Scaffold(
        resizeToAvoidBottomInset: true,
        appBar: AppBar(
          title: Text(doc?.name ?? 'Source editor'),
          actions: [
            IconButton(
                tooltip: 'Recent files',
                onPressed: recentFiles,
                icon: const Icon(Icons.history)),
            IconButton(
                tooltip: 'Save',
                onPressed: doc != null && doc.editable && !doc.saving
                    ? () => save(doc)
                    : null,
                icon: const Icon(Icons.save_outlined)),
            PopupMenuButton<String>(
              tooltip: 'Editor actions',
              onSelected: editorAction,
              itemBuilder: (_) => [
                const PopupMenuItem(value: 'open', child: Text('Open file')),
                const PopupMenuItem(
                    value: 'git', child: Text('Source Control')),
                const PopupMenuItem(
                    value: 'terminal', child: Text('Open Terminal')),
                const PopupMenuItem(
                    value: 'terminalSessions',
                    child: Text('View Existing Terminal Session')),
                const PopupMenuItem(
                    value: 'terminalNpm',
                    child: Text('Run Selected npm Script')),
                if (doc != null) ...[
                  if (gitBranch != null)
                    const PopupMenuItem(
                        value: 'gitFile', child: Text('File source control')),
                  const PopupMenuItem(
                      value: 'terminalHere',
                      child: Text('Open Terminal in Current Directory')),
                  if (isNodeEntry(doc.path))
                    const PopupMenuItem(
                        value: 'terminalRun',
                        child: Text('Run Current JavaScript File')),
                  if (running && doc.editable)
                    const PopupMenuItem(
                        value: 'restart',
                        child: Text('Save and restart server')),
                  const PopupMenuItem(value: 'line', child: Text('Go to line')),
                  const PopupMenuItem(
                      value: 'bracket', child: Text('Go to matching bracket')),
                  if (doc.editable)
                    const PopupMenuItem(
                        value: 'replace', child: Text('Find and replace')),
                  const PopupMenuItem(
                      value: 'validate', child: Text('Validate document')),
                  if (doc.editable && doc.syntax.name == 'JSON')
                    const PopupMenuItem(
                        value: 'format', child: Text('Format JSON')),
                  const PopupMenuItem(
                      value: 'history', child: Text('File history')),
                  CheckedPopupMenuItem(
                      value: 'wrap',
                      checked: wrap,
                      child: const Text('Word wrap')),
                  CheckedPopupMenuItem(
                      value: 'numbers',
                      checked: numbers,
                      child: const Text('Line numbers')),
                  const PopupMenuItem(
                      value: 'larger', child: Text('Increase font size')),
                  const PopupMenuItem(
                      value: 'smaller', child: Text('Decrease font size')),
                  const PopupMenuItem(
                      value: 'others', child: Text('Close other tabs')),
                  const PopupMenuItem(
                      value: 'all', child: Text('Close all tabs')),
                ],
                const PopupMenuItem(
                    value: 'preferences', child: Text('Editor preferences')),
              ],
            ),
          ],
        ),
        body: Column(
          children: [
            if (loading)
              const LinearProgressIndicator(semanticsLabel: 'Loading editor'),
            if (tabs.isNotEmpty)
              SizedBox(
                height: 52,
                child: ListView.builder(
                  scrollDirection: Axis.horizontal,
                  itemCount: tabs.length,
                  itemBuilder: (context, index) {
                    final item = tabs[index];
                    return Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 4),
                      child: InputChip(
                        label: Text(item.dirty ? '${item.name} •' : item.name),
                        selected: item == doc,
                        onSelected: (_) => select(item),
                        deleteButtonTooltipMessage: 'Close ${item.name}',
                        onDeleted: () => close([item]),
                      ),
                    );
                  },
                ),
              ),
            if (error != null)
              Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 12),
                  child: ErrorNotice(error!)),
            if (doc == null)
              Expanded(
                  child: Center(
                      child: TextButton(
                          onPressed: () => editorAction('open'),
                          child: const Text('Open a file')))),
            if (doc != null) Expanded(child: editor(doc)),
          ],
        ),
      ),
    );
  }

  Widget editor(EditorDocument doc) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    return CallbackShortcuts(
      bindings: {
        const SingleActivator(LogicalKeyboardKey.keyS, control: true): () =>
            save(doc),
        const SingleActivator(LogicalKeyboardKey.keyF, control: true): () =>
            find(doc),
        const SingleActivator(LogicalKeyboardKey.bracketRight, control: true):
            () => editorAction('bracket'),
      },
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 12),
            child: Text(
                '${doc.path} · ${doc.syntax.name}${doc.editable ? '' : ' · Read-only'}',
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
                style: theme.textTheme.bodySmall),
          ),
          if (gitBranch != null)
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 3),
              child: Text(
                  'Git · $gitBranch${gitModified ? ' · File changed' : ''}',
                  style: theme.textTheme.bodySmall,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis),
            ),
          if (running)
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 3),
              child: Text(
                  restartReason ??
                      'Server running · Saved changes may require a restart.',
                  style: theme.textTheme.bodySmall),
            ),
          if (doc.name == '.env' || doc.name.startsWith('.env.'))
            const Padding(
                padding: EdgeInsets.symmetric(horizontal: 12),
                child: Text(
                    'Plaintext source. Keystore environment profiles are managed in Environment.')),
          if (doc.recovered)
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12),
              child: Row(children: [
                const Expanded(child: Text('Recovered unsaved draft')),
                TextButton(
                    onPressed: () async {
                      await close([doc]);
                      if (mounted && !tabs.contains(doc)) await open(doc.path);
                    },
                    child: const Text('Discard draft')),
              ]),
            ),
          if (doc.external)
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12),
              child: Row(children: [
                Expanded(
                    child: Text(doc.missing
                        ? 'File removed or renamed'
                        : 'Source changed on disk')),
                TextButton(
                    onPressed: () => conflict(doc),
                    child: const Text('Review')),
              ]),
            ),
          if (doc.diagnostic case final String detail)
            ConstrainedBox(
              constraints: const BoxConstraints(maxHeight: 90),
              child: SingleChildScrollView(
                padding: const EdgeInsets.symmetric(horizontal: 12),
                child: SelectableText(detail),
              ),
            ),
          SizedBox(
            height: 48,
            child: ListView(
              scrollDirection: Axis.horizontal,
              children: [
                IconButton(
                    tooltip: 'Undo',
                    onPressed: doc.editable ? doc.editing.undo : null,
                    icon: const Icon(Icons.undo)),
                IconButton(
                    tooltip: 'Redo',
                    onPressed: doc.editable ? doc.editing.redo : null,
                    icon: const Icon(Icons.redo)),
                IconButton(
                    tooltip: 'Find in document',
                    onPressed: () => find(doc),
                    icon: const Icon(Icons.search)),
                IconButton(
                    tooltip: 'Go to line',
                    onPressed: () => editorAction('line'),
                    icon: const Icon(Icons.format_list_numbered)),
                if (running && doc.editable)
                  TextButton.icon(
                    onPressed:
                        doc.saving ? null : () => save(doc, restart: true),
                    icon: const Icon(Icons.restart_alt),
                    label: const Text('Save and restart'),
                  ),
              ],
            ),
          ),
          Expanded(
            child: CodeEditor(
              key: ValueKey(doc.editing),
              controller: doc.editing,
              scrollController: doc.scroll,
              focusNode: doc.focus,
              readOnly: !doc.editable,
              wordWrap: wrap,
              padding: const EdgeInsets.symmetric(vertical: 8, horizontal: 6),
              maxLengthSingleLineRendering: 16384,
              chunkAnalyzer: const NonCodeChunkAnalyzer(),
              style: CodeEditorStyle(
                fontSize: MediaQuery.textScalerOf(context).scale(font),
                fontFamily: 'monospace',
                textColor: scheme.onSurface,
                backgroundColor: scheme.surface,
                cursorColor: scheme.primary,
                cursorLineColor: scheme.surfaceContainerHighest,
                selectionColor: scheme.primaryContainer,
                codeTheme: theme.brightness == Brightness.dark
                    ? doc.syntax.dark
                    : doc.syntax.light,
              ),
              indicatorBuilder: !numbers
                  ? null
                  : (context, controller, _, notifier) => DefaultCodeLineNumber(
                      controller: controller, notifier: notifier),
              toolbarController: MobileSelectionToolbarController(
                builder: (
                        {required context,
                        required anchors,
                        required controller,
                        required onDismiss,
                        required onRefresh}) =>
                    AdaptiveTextSelectionToolbar.buttonItems(
                  anchors: anchors,
                  buttonItems: [
                    if (doc.editable)
                      ContextMenuButtonItem(
                          type: ContextMenuButtonType.cut,
                          onPressed: () {
                            controller.cut();
                            onDismiss();
                          }),
                    ContextMenuButtonItem(
                        type: ContextMenuButtonType.copy,
                        onPressed: () {
                          controller.copy();
                          onDismiss();
                        }),
                    if (doc.editable)
                      ContextMenuButtonItem(
                          type: ContextMenuButtonType.paste,
                          onPressed: () {
                            controller.paste();
                            onDismiss();
                          }),
                    ContextMenuButtonItem(
                        type: ContextMenuButtonType.selectAll,
                        onPressed: () {
                          controller.selectAll();
                          onRefresh();
                        }),
                  ],
                ),
              ),
            ),
          ),
          if (accessory &&
              doc.editable &&
              MediaQuery.viewInsetsOf(context).bottom > 0)
            SafeArea(
              top: false,
              child: SizedBox(
                height: 48,
                child: ListView(
                  scrollDirection: Axis.horizontal,
                  children: [
                    for (final symbol in const [
                      '{',
                      '}',
                      '[',
                      ']',
                      '(',
                      ')',
                      ';',
                      ':',
                      '=',
                      '/',
                      r'\',
                      '"',
                      "'",
                      '<',
                      '>',
                      '`',
                      'Tab'
                    ])
                      TextButton(
                        style: TextButton.styleFrom(
                            minimumSize: const Size(48, 48),
                            padding: EdgeInsets.zero),
                        onPressed: () {
                          if (symbol == 'Tab') {
                            doc.editing.applyIndent();
                          } else {
                            doc.editing.replaceSelection(symbol);
                          }
                          doc.focus.requestFocus();
                        },
                        child: Text(symbol),
                      ),
                  ],
                ),
              ),
            ),
        ],
      ),
    );
  }
}

class _SearchDialog extends StatefulWidget {
  const _SearchDialog(
      {required this.doc, required this.replaceMode, required this.limit});
  final EditorDocument doc;
  final bool replaceMode;
  final int limit;

  @override
  State<_SearchDialog> createState() => _SearchDialogState();
}

class _SearchDialogState extends State<_SearchDialog> {
  final find = TextEditingController(), replacement = TextEditingController();
  bool caseSensitive = false, whole = false;
  late bool replacing = widget.replaceMode;
  int cursor = -1;
  String? result;

  Pattern get pattern {
    final literal = RegExp.escape(find.text);
    return RegExp(whole ? '\\b(?:$literal)\\b' : literal,
        caseSensitive: caseSensitive);
  }

  CodeLineSelection selection(String text, int start, int end) {
    final before = text.substring(0, start);
    final line = '\n'.allMatches(before).length;
    final offset = start - before.lastIndexOf('\n') - 1;
    return CodeLineSelection(
        baseIndex: line,
        baseOffset: offset,
        extentIndex: line,
        extentOffset: offset + end - start);
  }

  void move(int direction, {bool replace = false, bool all = false}) {
    if (find.text.isEmpty || find.text.contains('\n')) return;
    final doc = widget.doc;
    final text = doc.editing.text;
    final matches = pattern.allMatches(text).toList(growable: false);
    if (matches.isEmpty) {
      setState(() => result = 'No matches');
      return;
    }
    if (all) {
      final next = text.replaceAll(pattern, replacement.text);
      if (utf8.encode(next).length > widget.limit) {
        setState(() => result = 'Replacement exceeds the editing limit');
        return;
      }
      doc.editing.replaceAll(pattern, replacement.text);
      setState(() {
        result = '${matches.length} replaced';
        cursor = -1;
      });
      return;
    }
    final index = replace && cursor >= 0
        ? cursor % matches.length
        : cursor < 0
            ? (direction > 0 ? 0 : matches.length - 1)
            : (cursor + direction) % matches.length;
    final match = matches[index];
    doc.editing.selection = selection(text, match.start, match.end);
    doc.scroll.makeCenterIfInvisible(doc.editing.selection.extent);
    if (replace) {
      if (utf8.encode(text).length -
              utf8.encode(match.group(0)!).length +
              utf8.encode(replacement.text).length >
          widget.limit) {
        setState(() => result = 'Replacement exceeds the editing limit');
        return;
      }
      doc.editing.replaceSelection(replacement.text);
    }
    setState(() {
      cursor = replace ? index - 1 : index;
      result = replace ? 'Match replaced' : '${index + 1} of ${matches.length}';
    });
  }

  @override
  void dispose() {
    find.dispose();
    replacement.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
        title: const Text('Find in document'),
        scrollable: true,
        content: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            TextField(
                controller: find,
                autofocus: true,
                maxLength: 256,
                onChanged: (_) => setState(() {
                      cursor = -1;
                      result = null;
                    }),
                onSubmitted: (_) => move(1),
                decoration: const InputDecoration(
                    labelText: 'Find text', counterText: '')),
            Wrap(spacing: 8, children: [
              FilterChip(
                  label: const Text('Match case'),
                  selected: caseSensitive,
                  onSelected: (value) => setState(() {
                        caseSensitive = value;
                        cursor = -1;
                      })),
              FilterChip(
                  label: const Text('Whole word'),
                  selected: whole,
                  onSelected: (value) => setState(() {
                        whole = value;
                        cursor = -1;
                      })),
              if (widget.doc.editable)
                FilterChip(
                    label: const Text('Replace'),
                    selected: replacing,
                    onSelected: (value) => setState(() => replacing = value)),
            ]),
            if (replacing)
              TextField(
                  controller: replacement,
                  maxLength: 256,
                  decoration: const InputDecoration(
                      labelText: 'Replace with', counterText: '')),
            if (result != null) Text(result!),
            Wrap(children: [
              IconButton(
                  tooltip: 'Previous match',
                  onPressed: () => move(-1),
                  icon: const Icon(Icons.keyboard_arrow_up)),
              IconButton(
                  tooltip: 'Next match',
                  onPressed: () => move(1),
                  icon: const Icon(Icons.keyboard_arrow_down)),
              if (replacing) ...[
                TextButton(
                    onPressed: () => move(1, replace: true),
                    child: const Text('Replace')),
                TextButton(
                    onPressed: () => move(1, all: true),
                    child: const Text('Replace all')),
              ],
            ]),
          ],
        ),
        actions: [
          TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('Done'))
        ],
      );
}
