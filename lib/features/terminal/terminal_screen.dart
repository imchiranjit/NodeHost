import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:xterm/xterm.dart';

import '../../platform.dart';
import 'terminal_api.dart';
import 'terminal_settings.dart';

bool isNodeEntry(String path) =>
    const {'js', 'mjs', 'cjs'}.contains(path.split('.').last);

Future<void> chooseTerminalNpm(
    BuildContext context, TerminalRow project) async {
  final scripts =
      (project['scripts'] as List?)?.whereType<String>().toList() ?? [];
  final script = await showDialog<String>(
    context: context,
    builder: (context) => SimpleDialog(
      title: const Text('Run npm script'),
      children: [
        if (scripts.isEmpty)
          const Padding(
              padding: EdgeInsets.all(16),
              child: Text('No npm scripts found.')),
        for (final script in scripts)
          SimpleDialogOption(
              onPressed: () => Navigator.pop(context, script),
              child: Text(script)),
      ],
    ),
  );
  if (script != null && context.mounted) {
    await openTerminal(context,
        project: project,
        type: 'NPM_COMMAND',
        directory: project['workingDirectory'] as String? ?? '',
        arguments: ['run', script]);
  }
}

Future<void> openTerminal(
  BuildContext context, {
  TerminalRow? project,
  String? type,
  String directory = '',
  String? entrypoint,
  List<String> arguments = const [],
}) =>
    Navigator.of(context).push<void>(MaterialPageRoute(
      builder: (_) => TerminalScreen(
          project: project,
          initial: type == null
              ? null
              : {
                  'sessionType': type,
                  'workingDirectory': directory,
                  if (entrypoint != null) 'entrypoint': entrypoint,
                  if (arguments.isNotEmpty) 'arguments': arguments,
                }),
    ));

class TerminalScreen extends StatefulWidget {
  const TerminalScreen({super.key, this.project, this.initial});
  final TerminalRow? project;
  final TerminalRow? initial;

  @override
  State<TerminalScreen> createState() => _TerminalScreenState();
}

class _TerminalScreenState extends State<TerminalScreen>
    with WidgetsBindingObserver {
  final tabs = <String, TerminalTab>{};
  final focus = FocusNode(debugLabel: 'Terminal input');
  List<TerminalRow> sessions = [];
  TerminalRow? settings;
  TerminalTab? current;
  StreamSubscription<dynamic>? events;
  Timer? poll;
  Timer? blink;
  bool cursorVisible = true;
  bool busy = false;
  bool loading = true;
  bool listing = false;
  bool paused = false;
  String? failure;
  String? lastError;
  List<TerminalRow> projects = [];

  String? get projectId => widget.project?['id'] as String?;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    focus.addListener(_blinkCursor);
    events = TerminalApi.events.listen((_) {
      if (!paused) unawaited(current?.pull());
    }, onError: (Object error) => report(error));
    poll = Timer.periodic(const Duration(milliseconds: 650), (_) {
      if (!paused) unawaited(refresh());
    });
    unawaited(load());
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    paused = state == AppLifecycleState.paused ||
        state == AppLifecycleState.detached;
    if (state == AppLifecycleState.resumed) {
      unawaited(refresh());
      unawaited(current?.pull());
    }
  }

  Future<void> load() async {
    try {
      final values = await TerminalApi.settings();
      final entries = await TerminalApi.sessions();
      projects = await NodeHost.projects();
      if (!mounted) return;
      setState(() {
        settings = values;
        sessions = entries;
        loading = false;
        failure = null;
      });
      if (widget.initial != null) {
        await create(widget.initial!);
      } else {
        final relevant = entries
            .where((row) => projectId == null || row['projectId'] == projectId)
            .toList();
        final last =
            values['restoreLast'] == true ? values['lastSessionId'] : null;
        final row =
            relevant.where((row) => row['sessionId'] == last).firstOrNull ??
                relevant.where(TerminalApi.active).firstOrNull;
        if (row != null) await select(row);
      }
    } catch (error) {
      if (mounted)
        setState(() {
          loading = false;
          failure = describe(error);
        });
    }
  }

  Future<void> refresh() async {
    if (listing || settings == null) return;
    listing = true;
    try {
      final entries = await TerminalApi.sessions();
      if (!mounted) return;
      for (final row in entries) {
        final tab = tabs[row['sessionId']];
        final started =
            tab != null && !tab.running && row['state'] == 'RUNNING';
        tab?.row = row;
        if (started) tab.requestResize();
      }
      final currentTab = current;
      final ids = entries.map((row) => row['sessionId']).toSet();
      for (final id in tabs.keys.where((id) => !ids.contains(id)).toList()) {
        final removed = tabs.remove(id);
        if (removed == current) current = null;
        removed?.dispose();
      }
      setState(() => sessions = entries);
      unawaited(currentTab?.pull());
    } catch (error) {
      if (mounted) report(error);
    } finally {
      listing = false;
    }
  }

  String describe(Object error) => error is PlatformException
      ? error.message ?? error.code
      : error.toString();

  void report(Object error) {
    if (!mounted || lastError == describe(error)) return;
    lastError = describe(error);
    ScaffoldMessenger.of(context)
        .showSnackBar(SnackBar(content: Text(lastError!)));
  }

  Future<void> select(TerminalRow row) async {
    final existing = current;
    if (existing?.id == row['sessionId']) return;
    if (existing != null) {
      unawaited(TerminalApi.call('detach', existing.args).catchError(report));
    }
    final id = row['sessionId'] as String;
    final tab = tabs.putIfAbsent(id, () {
      final tab =
          TerminalTab(row, settings?['scrollbackLines'] as int? ?? 2000, () {
        if (mounted) setState(() {});
      }, report);
      tab.selection.addListener(() {
        if (mounted &&
            settings?['copyOnSelection'] == true &&
            tab.selection.selection != null) {
          unawaited(copy(tab));
        }
      });
      return tab;
    });
    setState(() => current = tab);
    try {
      final data = await TerminalApi.call('attach', tab.args);
      if (!mounted || tab.disposed) return;
      tab.row = NodeHost.map(data);
      setState(() {});
      if (current == tab) unawaited(tab.pull());
    } catch (error) {
      report(error);
    }
  }

  Future<bool> confirm(String title, String content, String action) async =>
      await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          title: Text(title),
          content: Text(content),
          actions: [
            TextButton(
                onPressed: () => Navigator.pop(context, false),
                child: const Text('Cancel')),
            FilledButton(
                onPressed: () => Navigator.pop(context, true),
                child: Text(action)),
          ],
        ),
      ) ??
      false;

  Future<void> create(TerminalRow request) async {
    if (busy || !mounted) return;
    final type = request['sessionType'] as String;
    final id = request.containsKey('projectId')
        ? request['projectId']
        : (type == 'GENERAL_SHELL' ? null : projectId);
    final arguments = request['arguments'] as List<String>? ?? [];
    final mutation = type == 'NPM_COMMAND' &&
        arguments.isNotEmpty &&
        {'install', 'ci'}.contains(arguments.first);
    var profile = false;
    final confirmed = await showDialog<bool>(
        context: context,
        builder: (context) {
          return StatefulBuilder(
              builder: (context, setDialog) => AlertDialog(
                    title: Text(type == 'DIRECT_PROCESS'
                        ? 'Run JavaScript'
                        : 'Start terminal session'),
                    content: SingleChildScrollView(
                        child: Column(
                            mainAxisSize: MainAxisSize.min,
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                          const Text(
                              'Run only commands and projects you trust. Commands can access and modify files available to NodeHost.'),
                          if (id != null) ...[
                            const SizedBox(height: 12),
                            const Text(
                                'Terminal processes run independently of managed servers. Shell, npm and Git changes are made directly to project files. The shell shares NodeHost’s app UID. Use Source Control and the package manager for coordinated operations.'),
                            if (mutation)
                              const Padding(
                                  padding: EdgeInsets.only(top: 12),
                                  child: Text(
                                      'This npm operation changes dependencies. Stop managed hosting for this project first.')),
                            CheckboxListTile(
                                contentPadding: EdgeInsets.zero,
                                value: profile,
                                title: const Text(
                                    'Load active environment profile'),
                                subtitle:
                                    const Text('Includes configured secrets.'),
                                onChanged: (value) =>
                                    setDialog(() => profile = value ?? false)),
                          ],
                        ])),
                    actions: [
                      TextButton(
                          onPressed: () => Navigator.pop(context, false),
                          child: const Text('Cancel')),
                      FilledButton(
                          onPressed: () => Navigator.pop(context, true),
                          child: const Text('Trust and start')),
                    ],
                  ));
        });
    if (confirmed != true || !mounted) return;
    setState(() => busy = true);
    try {
      final row = NodeHost.map(await TerminalApi.call('create', {
        ...request,
        if (id != null) 'projectId': id,
        'confirmed': true,
        'loadEnvironmentProfile': profile,
        if (mutation) 'confirmMutation': true,
      }));
      if (!mounted) return;
      await select(row);
      await refresh();
    } catch (error) {
      report(error);
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> newSession() async {
    String? selectedProject = projectId;
    var type = settings?['defaultType'] as String? ?? 'GENERAL_SHELL';
    if (selectedProject != null) type = 'PROJECT_SHELL';
    if (type == 'PROJECT_SHELL' && projects.isEmpty) type = 'GENERAL_SHELL';
    selectedProject ??=
        type == 'PROJECT_SHELL' ? projects.first['id'] as String : null;
    final request = await showDialog<TerminalRow>(
        context: context,
        builder: (context) {
          return StatefulBuilder(
              builder: (context, setDialog) => AlertDialog(
                    title: const Text('New session'),
                    content: Column(mainAxisSize: MainAxisSize.min, children: [
                      DropdownButtonFormField<String>(
                        initialValue: type,
                        decoration:
                            const InputDecoration(labelText: 'Session type'),
                        items: const [
                          DropdownMenuItem(
                              value: 'GENERAL_SHELL',
                              child: Text('General shell')),
                          DropdownMenuItem(
                              value: 'PROJECT_SHELL',
                              child: Text('Project shell')),
                          DropdownMenuItem(
                              value: 'NODE_REPL', child: Text('Node REPL')),
                        ],
                        onChanged: (value) => setDialog(() {
                          type = value!;
                          if (type == 'PROJECT_SHELL' && projects.isNotEmpty) {
                            selectedProject ??= projects.first['id'] as String;
                          }
                        }),
                      ),
                      if (type != 'GENERAL_SHELL')
                        DropdownButtonFormField<String>(
                          isExpanded: true,
                          initialValue: selectedProject,
                          decoration:
                              const InputDecoration(labelText: 'Project'),
                          items: [
                            if (type == 'NODE_REPL')
                              const DropdownMenuItem(
                                  value: '', child: Text('Terminal home')),
                            for (final row in projects)
                              DropdownMenuItem(
                                  value: row['id'] as String,
                                  child: Text(row['name'].toString(),
                                      overflow: TextOverflow.ellipsis)),
                          ],
                          onChanged: (value) =>
                              setDialog(() => selectedProject = value),
                        ),
                    ]),
                    actions: [
                      TextButton(
                          onPressed: () => Navigator.pop(context),
                          child: const Text('Cancel')),
                      FilledButton(
                        onPressed: type == 'PROJECT_SHELL' &&
                                (selectedProject ?? '').isEmpty
                            ? null
                            : () => Navigator.pop(context, {
                                  'sessionType': type,
                                  if (type != 'GENERAL_SHELL' &&
                                      selectedProject != null)
                                    'projectId': selectedProject!.isEmpty
                                        ? null
                                        : selectedProject,
                                }),
                        child: const Text('Continue'),
                      ),
                    ],
                  ));
        });
    if (request != null && mounted) await create(request);
  }

  Future<void> copy(TerminalTab tab) async {
    final range = tab.selection.selection;
    if (range == null) return;
    await Clipboard.setData(
        ClipboardData(text: tab.terminal.buffer.getText(range)));
  }

  Future<void> paste(TerminalTab tab) async {
    final clipboard = await Clipboard.getData(Clipboard.kTextPlain);
    if (!mounted || current != tab || !tab.running) return;
    final value = clipboard?.text;
    if (value == null || value.isEmpty) return;
    final text =
        value.replaceAll(RegExp(r'[\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f]'), '');
    if (settings?['confirmPaste'] != false &&
        (text.contains('\n') || text.contains('\r')) &&
        !await confirm(
            'Paste multiple lines?',
            'Line breaks may run commands immediately in the current program.',
            'Paste')) return;
    if (mounted && current == tab && tab.running) tab.terminal.paste(text);
  }

  Future<void> close(TerminalTab tab) async {
    if (TerminalApi.active(tab.row) &&
        !await confirm(
            'Close ${tab.row['title']}?',
            'The session and its managed processes will be stopped.',
            'Close session')) return;
    await TerminalApi.call(
        TerminalApi.active(tab.row) ? 'close' : 'forget', tab.args);
  }

  Future<void> chooser() async {
    final row = await showModalBottomSheet<TerminalRow>(
      context: context,
      showDragHandle: true,
      builder: (context) => SafeArea(
          child: ListView(shrinkWrap: true, children: [
        const Padding(
            padding: EdgeInsets.all(16), child: Text('Terminal sessions')),
        for (final row in sessions)
          ListTile(
            title: Text(row['title'].toString()),
            subtitle: Text(
                '${typeLabel(row['sessionType'])} · ${association(row)}\n${status(row)}'
                '${row['uptimeMs'] == null ? '' : ' · ${(row['uptimeMs'] as int) ~/ 1000}s'}'),
            isThreeLine: true,
            onTap: () => Navigator.pop(context, row),
            trailing: TerminalApi.active(row)
                ? IconButton(
                    tooltip: 'Close session',
                    icon: const Icon(Icons.close),
                    onPressed: () {
                      Navigator.pop(context);
                      unawaited(closeFromChooser(row));
                    },
                  )
                : null,
          ),
        if (sessions.isEmpty)
          const ListTile(title: Text('No terminal sessions')),
      ])),
    );
    if (row != null && mounted) await select(row);
  }

  Future<void> closeFromChooser(TerminalRow row) async {
    if (await confirm('Close ${row['title']}?',
        'Stop the terminal and its managed processes?', 'Close session')) {
      await TerminalApi.call('close',
          {'sessionId': row['sessionId'], 'generation': row['generation']});
      await refresh();
    }
  }

  Future<String?> prompt(String title, String hint, {String value = ''}) async {
    final controller = TextEditingController(text: value);
    try {
      return await showDialog<String>(
          context: context,
          builder: (context) => AlertDialog(
                title: Text(title),
                content: TextField(
                    controller: controller,
                    autofocus: true,
                    decoration: InputDecoration(labelText: hint),
                    onSubmitted: (text) => Navigator.pop(context, text)),
                actions: [
                  TextButton(
                      onPressed: () => Navigator.pop(context),
                      child: const Text('Cancel')),
                  FilledButton(
                      onPressed: () => Navigator.pop(context, controller.text),
                      child: const Text('Apply')),
                ],
              ));
    } finally {
      WidgetsBinding.instance.addPostFrameCallback((_) => controller.dispose());
    }
  }

  Future<void> history(TerminalTab tab) async {
    final entries = (await TerminalApi.call('history.list', tab.args) as List)
        .cast<String>();
    if (!mounted) return;
    var query = '';
    final action = await showDialog<String>(
        context: context,
        builder: (context) => StatefulBuilder(
              builder: (context, setDialog) => AlertDialog(
                title: const Text('Saved commands'),
                content: SizedBox(
                    width: 480,
                    height: 240,
                    child: Column(children: [
                      TextField(
                          decoration: const InputDecoration(
                              labelText: 'Search commands'),
                          onChanged: (text) =>
                              setDialog(() => query = text.toLowerCase())),
                      Expanded(
                          child: ListView(children: [
                        for (final command in entries.where(
                            (entry) => entry.toLowerCase().contains(query)))
                          ListTile(
                              title: Text(command),
                              onTap: () =>
                                  Navigator.pop(context, 'insert:$command')),
                      ])),
                    ])),
                actions: [
                  TextButton(
                      onPressed: () => Navigator.pop(context, 'clear'),
                      child: const Text('Clear')),
                  FilledButton(
                      onPressed: () => Navigator.pop(context, 'remember'),
                      child: const Text('Save a command')),
                ],
              ),
            ));
    if (!mounted) return;
    if (action == 'remember') {
      final command =
          await prompt('Save command', 'Command text may contain secrets');
      if (command != null && command.isNotEmpty) {
        await TerminalApi.call('history.remember',
            {...tab.args, 'command': command, 'confirmed': true});
      }
    } else if (action == 'clear' &&
        await confirm('Clear saved commands?',
            'Remove saved commands for this scope.', 'Clear')) {
      await TerminalApi.call('history.clear', tab.args);
    } else if (action?.startsWith('insert:') == true && tab.running) {
      tab.terminal.paste(action!.substring(7));
    }
  }

  Future<void> menu(String action) async {
    final tab = current;
    try {
      switch (action) {
        case 'sessions':
          await chooser();
        case 'settings':
          final result = await Navigator.push<dynamic>(context,
              MaterialPageRoute(builder: (_) => TerminalSettings(settings!)));
          if (!mounted || result == null) return;
          final next = NodeHost.map(result);
          if (next['scrollbackLines'] != settings?['scrollbackLines']) {
            final row = tab?.row;
            current = null;
            for (final item in tabs.values) {
              item.dispose();
            }
            tabs.clear();
            setState(() => settings = next);
            if (row != null) await select(row);
          } else {
            setState(() => settings = next);
          }
          _blinkCursor();
        case 'larger':
        case 'smaller':
          final size = (settings?['fontSize'] as int? ?? 14) +
              (action == 'larger' ? 1 : -1);
          final result = await TerminalApi.call(
              'settings.update', {'fontSize': size.clamp(9, 28)});
          if (mounted) setState(() => settings = NodeHost.map(result));
        case 'copy':
          if (tab != null) await copy(tab);
        case 'copyAll':
          if (tab != null)
            await Clipboard.setData(
                ClipboardData(text: tab.terminal.buffer.getText()));
        case 'paste':
          if (tab != null) await paste(tab);
        case 'clear':
          if (tab != null) await tab.clear();
        case 'rename':
          if (tab == null) return;
          final title = await prompt('Rename session', 'Session name',
              value: tab.row['title'].toString());
          if (title != null && title.trim().isNotEmpty)
            await TerminalApi.call('rename', {...tab.args, 'title': title});
        case 'close':
          if (tab != null) await close(tab);
        case 'closeOthers':
        case 'closeAll':
          if (!await confirm(
              action == 'closeAll'
                  ? 'Close all terminals?'
                  : 'Close other terminals?',
              'Running terminal sessions in this selection will be stopped.',
              'Close sessions')) return;
          if (action == 'closeAll') {
            await TerminalApi.call('closeAll');
          } else {
            for (final row in sessions.where((row) =>
                TerminalApi.active(row) && row['sessionId'] != tab?.id)) {
              await TerminalApi.call('close', {
                'sessionId': row['sessionId'],
                'generation': row['generation']
              });
            }
          }
        case 'history':
          if (tab != null) await history(tab);
        case 'search':
          if (tab == null) return;
          final query = await prompt('Search retained output', 'Text to find');
          if (!mounted || query == null || query.isEmpty) return;
          final matches = tab.terminal.buffer
              .getText()
              .split('\n')
              .where((line) => line.toLowerCase().contains(query.toLowerCase()))
              .take(100)
              .toList();
          await showDialog<void>(
              context: context,
              builder: (context) => AlertDialog(
                    title: Text(matches.isEmpty
                        ? 'No matching lines'
                        : 'Matching lines'),
                    content: SizedBox(
                        width: 500,
                        child: SingleChildScrollView(
                            child: SelectableText(matches.join('\n'),
                                style:
                                    const TextStyle(fontFamily: 'monospace')))),
                    actions: [
                      TextButton(
                          onPressed: () => Navigator.pop(context),
                          child: const Text('Done'))
                    ],
                  ));
      }
      await refresh();
    } catch (error) {
      report(error);
    }
  }

  void _blinkCursor() {
    blink?.cancel();
    if (!mounted) return;
    setState(() => cursorVisible = true);
    if (focus.hasFocus && settings?['cursorBlink'] == true) {
      blink = Timer.periodic(const Duration(milliseconds: 550), (_) {
        if (mounted) setState(() => cursorVisible = !cursorVisible);
      });
    }
  }

  String association(TerminalRow row) {
    final id = row['projectId'];
    if (id == null) return 'Terminal home';
    return projects
            .where((project) => project['id'] == id)
            .firstOrNull?['name']
            ?.toString() ??
        'Project';
  }

  String typeLabel(dynamic type) =>
      const {
        'GENERAL_SHELL': 'General shell',
        'PROJECT_SHELL': 'Project shell',
        'NODE_REPL': 'Node REPL',
        'NPM_COMMAND': 'npm command',
        'DIRECT_PROCESS': 'Node script',
      }[type] ??
      'Terminal';

  String status(TerminalRow row) {
    if (row['error'] == 'TERMINAL_INTERRUPTED') return 'Interrupted';
    if (row['error'] != null) return 'Failed · ${row['error']}';
    final state = row['state'].toString().toLowerCase();
    return '${state[0].toUpperCase()}${state.substring(1)}'
        '${row['exitCode'] == null ? '' : ' · exit ${row['exitCode']}'}';
  }

  Widget tabBar() => SingleChildScrollView(
        padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 4),
        scrollDirection: Axis.horizontal,
        child: Row(children: [
          for (final row in sessions)
            Padding(
              padding: const EdgeInsets.only(right: 6),
              child: ChoiceChip(
                showCheckmark: false,
                selected: current?.id == row['sessionId'],
                avatar: Icon(
                    TerminalApi.active(row)
                        ? Icons.terminal
                        : Icons.stop_circle_outlined,
                    size: 16),
                label: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 125),
                    child: Text(row['title'].toString(),
                        overflow: TextOverflow.ellipsis)),
                onSelected: (_) => select(row),
              ),
            ),
        ]),
      );

  Widget toolbar(TerminalTab tab) => SingleChildScrollView(
        scrollDirection: Axis.horizontal,
        padding: const EdgeInsets.symmetric(horizontal: 4),
        child: Row(children: [
          for (final modifier in ['CTRL', 'ALT', 'SHIFT'])
            Padding(
                padding: const EdgeInsets.symmetric(horizontal: 2),
                child: FilterChip(
                  showCheckmark: false,
                  label: Text(modifier),
                  selected: switch (modifier) {
                    'CTRL' => tab.ctrl,
                    'ALT' => tab.alt,
                    _ => tab.shift
                  },
                  onSelected: (active) => setState(() {
                    switch (modifier) {
                      case 'CTRL':
                        tab.ctrl = active;
                      case 'ALT':
                        tab.alt = active;
                      default:
                        tab.shift = active;
                    }
                  }),
                )),
          for (final key in const {
            'ESC': TerminalKey.escape,
            'TAB': TerminalKey.tab,
            '↑': TerminalKey.arrowUp,
            '↓': TerminalKey.arrowDown,
            '←': TerminalKey.arrowLeft,
            '→': TerminalKey.arrowRight,
            'HOME': TerminalKey.home,
            'END': TerminalKey.end,
            'PGUP': TerminalKey.pageUp,
            'PGDN': TerminalKey.pageDown,
          }.entries)
            TextButton(
                onPressed: () => tab.sendKey(key.value), child: Text(key.key)),
          for (final char in ['/', '~', '-', '|', '\\', ':'])
            TextButton(
                onPressed: () => tab.terminal.textInput(char),
                child: Text(char)),
          for (final char in ['C', 'D', 'Z', 'L', 'U', 'W'])
            TextButton(
                onPressed: () =>
                    tab.send(String.fromCharCode(char.codeUnitAt(0) - 64)),
                child: Text('Ctrl+$char')),
        ]),
      );

  GlobalObjectKey<TerminalViewState> terminalKey(TerminalTab tab) =>
      GlobalObjectKey<TerminalViewState>(tab.terminal);

  Widget console(TerminalTab tab) => LayoutBuilder(builder: (context, bounds) {
        final light = settings?['theme'] == 'light' ||
            (settings?['theme'] != 'dark' &&
                Theme.of(context).brightness == Brightness.light);
        final keyboard = MediaQuery.viewInsetsOf(context).bottom > 0;
        final compact = bounds.maxHeight < 240;
        return Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              if (!compact)
                Padding(
                    padding:
                        const EdgeInsets.symmetric(horizontal: 12, vertical: 5),
                    child: Text(
                        '${association(tab.row)} · ${status(tab.row)} · '
                        '${tab.row['columns']} × ${tab.row['rows']}'
                        '${tab.row['environmentProfile'] == null ? '' : ' · ${tab.row['environmentProfile']}'}',
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: Theme.of(context).textTheme.bodySmall)),
              if (tab.lostOutput && !compact)
                const Padding(
                    padding: EdgeInsets.symmetric(horizontal: 12),
                    child: Text(
                        'Older output was dropped. The screen was rebuilt from retained bytes.')),
              Expanded(
                  child: TerminalView(
                tab.terminal,
                key: terminalKey(tab),
                controller: tab.selection,
                focusNode: focus,
                theme: terminalTheme(light, cursorVisible),
                textStyle: TerminalStyle(
                  fontFamily: settings?['fontFamily'] as String? ?? 'monospace',
                  fontSize: (settings?['fontSize'] as int? ?? 14).toDouble(),
                  height: (settings?['lineHeight'] as int? ?? 115) / 100,
                ),
                padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 4),
                cursorType: switch (settings?['cursorStyle']) {
                  'bar' => TerminalCursorType.verticalBar,
                  'underline' => TerminalCursorType.underline,
                  _ => TerminalCursorType.block,
                },
                readOnly: !tab.running,
                deleteDetection: true,
                shortcuts: const {},
                onKeyEvent: (_, event) {
                  if (event is! KeyDownEvent) return KeyEventResult.ignored;
                  final keyboard = HardwareKeyboard.instance;
                  if (keyboard.isControlPressed && keyboard.isShiftPressed) {
                    if (event.logicalKey == LogicalKeyboardKey.keyV &&
                        tab.running) {
                      unawaited(paste(tab));
                      return KeyEventResult.handled;
                    }
                    if (event.logicalKey == LogicalKeyboardKey.keyC) {
                      unawaited(copy(tab));
                      return KeyEventResult.handled;
                    }
                  }
                  return KeyEventResult.ignored;
                },
              )),
              if (settings?['toolbar'] != false &&
                  tab.running &&
                  (keyboard || !compact))
                toolbar(tab),
            ]);
      });

  @override
  Widget build(BuildContext context) {
    final tab = current;
    return Scaffold(
      appBar: AppBar(title: const Text('Terminal'), actions: [
        if (tab?.running == true)
          IconButton(
            tooltip: 'Show terminal keyboard',
            onPressed: () {
              final view = terminalKey(tab!).currentState;
              view?.closeKeyboard();
              view?.requestKeyboard();
            },
            icon: const Icon(Icons.keyboard_outlined),
          ),
        IconButton(
            tooltip: 'New session',
            onPressed: settings == null || busy ? null : newSession,
            icon: const Icon(Icons.add)),
        PopupMenuButton<String>(
          enabled: settings != null,
          onSelected: menu,
          itemBuilder: (_) => [
            const PopupMenuItem(
                value: 'sessions', child: Text('Session chooser')),
            const PopupMenuItem(
                value: 'settings', child: Text('Terminal settings')),
            if (tab != null) ...[
              const PopupMenuDivider(),
              const PopupMenuItem(
                  value: 'rename', child: Text('Rename session')),
              const PopupMenuItem(value: 'copy', child: Text('Copy selection')),
              const PopupMenuItem(
                  value: 'copyAll', child: Text('Copy retained text')),
              if (tab.running)
                const PopupMenuItem(value: 'paste', child: Text('Paste')),
              const PopupMenuItem(
                  value: 'search', child: Text('Search output')),
              const PopupMenuItem(
                  value: 'clear', child: Text('Clear scrollback')),
              const PopupMenuItem(value: 'larger', child: Text('Larger text')),
              const PopupMenuItem(
                  value: 'smaller', child: Text('Smaller text')),
              if (settings?['historyMode'] != 'off')
                const PopupMenuItem(
                    value: 'history', child: Text('Saved commands')),
              const PopupMenuDivider(),
              PopupMenuItem(
                  value: 'close',
                  child: Text(TerminalApi.active(tab.row)
                      ? 'Close session'
                      : 'Remove session')),
              const PopupMenuItem(
                  value: 'closeOthers', child: Text('Close other sessions')),
            ],
            const PopupMenuItem(
                value: 'closeAll', child: Text('Close all sessions')),
          ],
        ),
      ]),
      body: SafeArea(child: LayoutBuilder(builder: (context, constraints) {
        if (loading) return const Center(child: CircularProgressIndicator());
        if (failure != null)
          return Center(
              child: Column(mainAxisSize: MainAxisSize.min, children: [
            Text(failure!),
            TextButton(onPressed: load, child: const Text('Retry')),
          ]));
        final compact = constraints.maxHeight < 235;
        return Column(children: [
          if (!compact && sessions.isNotEmpty) tabBar(),
          Expanded(
              child: tab == null
                  ? Center(
                      child: FilledButton.icon(
                          onPressed: busy ? null : newSession,
                          icon: const Icon(Icons.terminal),
                          label: const Text('New terminal session')))
                  : console(tab)),
        ]);
      })),
    );
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    poll?.cancel();
    blink?.cancel();
    unawaited(events?.cancel());
    if (current case final tab?) {
      unawaited(TerminalApi.call('detach', tab.args).catchError((_) {}));
    }
    for (final tab in tabs.values) {
      tab.dispose();
    }
    focus.dispose();
    super.dispose();
  }
}

TerminalTheme terminalTheme(bool light, bool cursor) {
  const dark = TerminalThemes.defaultTheme;
  return TerminalTheme(
    cursor: !cursor
        ? Colors.transparent
        : light
            ? const Color(0xff161b26)
            : dark.cursor,
    selection: light ? const Color(0xffb6d1f5) : dark.selection,
    foreground: light ? const Color(0xff151b27) : dark.foreground,
    background: light ? const Color(0xfff4f6fa) : dark.background,
    black: light ? const Color(0xff1b2130) : dark.black,
    red: light ? const Color(0xffa2162c) : dark.red,
    green: light ? const Color(0xff006443) : dark.green,
    yellow: light ? const Color(0xff705200) : dark.yellow,
    blue: light ? const Color(0xff12559f) : dark.blue,
    magenta: light ? const Color(0xff812b84) : dark.magenta,
    cyan: light ? const Color(0xff00647a) : dark.cyan,
    white: light ? const Color(0xff5b606c) : dark.white,
    brightBlack: light ? const Color(0xff535966) : dark.brightBlack,
    brightRed: light ? const Color(0xffb21237) : dark.brightRed,
    brightGreen: light ? const Color(0xff006f50) : dark.brightGreen,
    brightYellow: light ? const Color(0xff795800) : dark.brightYellow,
    brightBlue: light ? const Color(0xff00439c) : dark.brightBlue,
    brightMagenta: light ? const Color(0xff982c94) : dark.brightMagenta,
    brightCyan: light ? const Color(0xff006c80) : dark.brightCyan,
    brightWhite: light ? const Color(0xff303849) : dark.brightWhite,
    searchHitBackground: dark.searchHitBackground,
    searchHitBackgroundCurrent: dark.searchHitBackgroundCurrent,
    searchHitForeground: dark.searchHitForeground,
  );
}
