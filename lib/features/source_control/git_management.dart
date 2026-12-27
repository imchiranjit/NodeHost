import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../core/ui.dart';
import '../../platform.dart';
import 'git_api.dart';
import 'git_diff.dart';

class GitBranchesScreen extends StatefulWidget {
  const GitBranchesScreen({super.key, required this.api});
  final GitApi api;

  @override
  State<GitBranchesScreen> createState() => _GitBranchesScreenState();
}

class _GitBranchesScreenState extends State<GitBranchesScreen> {
  late Future<List<GitRow>> branches = widget.api.rows('branches.list');

  void reload() => setState(() => branches = widget.api.rows('branches.list'));

  Future<void> act(String method, GitRow branch) async {
    final name = branch['name'] as String?;
    final GitRow args = {if (name != null) 'branch': name};
    try {
      if (method == 'create' || method == 'rename' || method == 'upstream') {
        final values = await gitFields(
            context,
            '${readableState(method)} branch',
            readableState(method),
            switch (method) {
              'rename' => {'newBranch': 'New local branch name'},
              'upstream' => {
                  'remote': 'Remote',
                  'upstreamBranch': 'Remote branch'
                },
              _ => {
                  'branch': 'Local branch name',
                  'revision': 'Starting commit hash (optional)'
                },
            },
            initial: method == 'upstream' ? {'remote': 'origin'} : {});
        if (values == null) return;
        values.removeWhere((key, value) => key == 'revision' && value == '');
        args.addAll(values);
      } else if (method == 'delete') {
        if (!await confirmAction(
            context,
            'Delete branch?',
            'Delete local branch $name if Git considers it merged.',
            'Delete branch')) return;
        args['confirmed'] = true;
      } else if (method == 'switch') {
        final state = await widget.api.read('status');
        if (!mounted) return;
        final dirty = state['dirty'] == true;
        final action = dirty
            ? await showDialog<String>(
                context: context,
                builder: (context) => AlertDialog(
                  title: const Text('Working tree has changes'),
                  content: const Text(
                      'Commit changes first, or open Stashes to save them. Git can also attempt a switch while preserving changes.'),
                  actions: [
                    TextButton(
                        onPressed: () => Navigator.pop(context),
                        child: const Text('Cancel')),
                    TextButton(
                        onPressed: () => Navigator.pop(context, 'stash'),
                        child: const Text('Open Stashes')),
                    FilledButton(
                        onPressed: () => Navigator.pop(context, 'switch'),
                        child: const Text('Switch if safe')),
                  ],
                ),
              )
            : await confirmAction(
                    context,
                    'Switch to $name?',
                    'Switch the working tree to the selected local branch.',
                    'Switch branch')
                ? 'switch'
                : null;
        if (!mounted || action == null) return;
        if (action == 'stash') {
          await gitPage<void>(context, GitStashScreen(api: widget.api));
          return;
        }
        args.addAll(
            {'token': state['token'], 'confirmed': true, 'allowDirty': dirty});
      } else if (method == 'merge') {
        final preview = await widget.api.read('merge.preview', args);
        if (!mounted) return;
        if (preview['dirty'] == true) {
          gitNotice(
              context, 'Commit or stash working-tree changes before merging.');
          return;
        }
        final detail = preview['fastForward'] == true
            ? 'Git can fast-forward to $name.'
            : 'This merge can produce conflicts. Review the merged changes and explicitly continue to create its commit.';
        if (!await confirmAction(
            context, 'Merge $name?', detail, 'Merge branch')) return;
        args.addAll({...preview, 'confirmed': true});
      }
      if (!mounted) return;
      final result = await widget.api.run(
          context,
          method == 'merge' ? 'merge' : 'branches.$method',
          '${readableState(method)} branch',
          args);
      if (mounted) {
        reload();
        if (result?['state'] == 'CONFLICT') {
          gitNotice(context,
              'Return to Source Control to resolve the merge conflicts.');
        } else if (method == 'merge' && result != null) {
          gitNotice(context, 'Review the merge in Source Control.');
        }
      }
    } catch (failure) {
      if (mounted) gitNotice(context, errorMessage(failure));
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('Branches and tags'), actions: [
          IconButton(
              tooltip: 'Create local branch',
              icon: const Icon(Icons.add),
              onPressed: () => act('create', {})),
          IconButton(
              tooltip: 'Refresh branches',
              icon: const Icon(Icons.refresh),
              onPressed: reload),
        ]),
        body: GitRows(
            future: branches,
            empty: 'No branch commits yet',
            retry: reload,
            tile: (branch) {
              final local = branch['kind'] == 'heads';
              final current = branch['current'] == true;
              return ListTile(
                leading: Icon(current
                    ? Icons.check_circle_outline
                    : branch['kind'] == 'tags'
                        ? Icons.sell_outlined
                        : Icons.account_tree_outlined),
                title: Text(branch['name'].toString()),
                subtitle: Text(current
                    ? 'Current branch'
                    : branch['upstream']?.toString() ??
                        (local
                            ? 'Local branch'
                            : branch['kind'] == 'tags'
                                ? 'Tag'
                                : 'Remote-tracking branch')),
                trailing: PopupMenuButton<String>(
                  tooltip: 'Branch actions',
                  onSelected: (method) {
                    if (method == 'copy') {
                      Clipboard.setData(
                          ClipboardData(text: branch['hash'].toString()));
                    } else if (method == 'from') {
                      createFrom(branch['hash'].toString());
                    } else {
                      act(method, branch);
                    }
                  },
                  itemBuilder: (_) => [
                    if (local && !current)
                      const PopupMenuItem(
                          value: 'switch', child: Text('Switch branch')),
                    if (local && !current)
                      const PopupMenuItem(
                          value: 'merge',
                          child: Text('Merge into current branch')),
                    if (local)
                      const PopupMenuItem(
                          value: 'rename', child: Text('Rename')),
                    if (local)
                      const PopupMenuItem(
                          value: 'upstream', child: Text('Set upstream')),
                    if (local && !current)
                      const PopupMenuItem(
                          value: 'delete', child: Text('Delete merged branch')),
                    const PopupMenuItem(
                        value: 'from',
                        child: Text('Create branch from this revision')),
                    const PopupMenuItem(
                        value: 'copy', child: Text('Copy commit hash')),
                  ],
                ),
              );
            }),
      );

  Future<void> createFrom(String hash) async {
    final values = await gitFields(context, 'New branch from revision',
        'Create branch', {'branch': 'Local branch name'},
        note: hash);
    if (values == null || !mounted) return;
    try {
      await widget.api.run(context, 'branches.create', 'Create branch',
          {...values, 'revision': hash});
      if (mounted) reload();
    } catch (failure) {
      if (mounted) gitNotice(context, errorMessage(failure));
    }
  }
}

class GitRemotesScreen extends StatefulWidget {
  const GitRemotesScreen({super.key, required this.api});
  final GitApi api;

  @override
  State<GitRemotesScreen> createState() => _GitRemotesScreenState();
}

class _GitRemotesScreenState extends State<GitRemotesScreen> {
  late Future<List<GitRow>> remotes = widget.api.rows('remotes.list');

  void reload() => setState(() => remotes = widget.api.rows('remotes.list'));

  Future<void> act(String action, [GitRow row = const {}]) async {
    final name = row['name'];
    final args = <String, dynamic>{if (name != null) 'remote': name};
    try {
      switch (action) {
        case 'add' || 'update' || 'rename':
          final values = await gitFields(
              context,
              '${readableState(action)} remote',
              'Save remote',
              switch (action) {
                'add' => {
                    'remote': 'Remote name',
                    'url': 'HTTPS repository URL'
                  },
                'rename' => {'newRemote': 'New remote name'},
                _ => {'url': 'HTTPS repository URL'},
              },
              initial: action == 'add' ? {'remote': 'origin'} : row);
          if (values == null || !mounted) return;
          if (action == 'add') args['remote'] = values['remote'];
          if (action == 'rename') args['newRemote'] = values['newRemote'];
          if (action != 'rename') args['url'] = values['url'];
          await widget.api.run(context, 'remotes.$action', 'Save remote', args);
        case 'remove':
          if (!await confirmAction(
              context,
              'Remove $name?',
              'Remove this remote and its remote-tracking references. Local branch commits remain available.',
              'Remove remote')) return;
          if (!mounted) return;
          await widget.api.run(context, 'remotes.remove', 'Remove remote',
              {...args, 'confirmed': true});
        case 'credentials':
          await gitPage<void>(
              context, GitCredentialsScreen(url: row['url'] as String));
        case 'test' || 'fetch':
          final options = await networkOptions(context, row['url'] as String,
              action == 'test' ? 'Test HTTPS connection' : 'Fetch from $name',
              fields: const {},
              flags: action == 'fetch' ? {'tags': 'Fetch tags'} : {});
          if (options == null || !mounted) return;
          if (action == 'test') {
            final result =
                await widget.api.read('remotes.test', {...args, ...options});
            if (mounted)
              gitNotice(context,
                  'HTTPS connection verified. ${(result['refs'] as List).length} references shown.');
          } else {
            await widget.api
                .run(context, 'fetch', 'Fetch remote', {...args, ...options});
          }
        case 'push':
          await push(row);
        default:
          await pull(row, deploy: action == 'deploy');
      }
      if (mounted) reload();
    } catch (failure) {
      if (mounted) gitNotice(context, errorMessage(failure));
    }
  }

  Future<void> push(GitRow remote) async {
    final status = await widget.api.read('status');
    if (!mounted) return;
    final options = await networkOptions(
        context, remote['url'] as String, 'Preview push',
        fields: {'branch': 'Local branch'},
        initial: {'branch': status['branch']},
        flags: {'setUpstream': 'Set upstream for this branch'});
    if (options == null) return;
    final args = {...options, 'remote': remote['name']};
    final preview = await widget.api.read('push.preview', args);
    if (!mounted) return;
    final paths = (preview['sensitive'] as List).join('\n');
    final destination = preview['url'];
    final branch = preview['branch'];
    final count = preview['outgoing'];
    final approved = await gitFields(
        context, 'Confirm push', 'Push branch', const {},
        flags: {
          if (paths.isNotEmpty)
            'confirmSensitive': 'I reviewed the flagged paths'
        },
        note:
            'Destination $destination\nBranch $branch\n$count locally known outgoing commits.'
            '${preview['knownRemoteHead'] == null ? '\nNo local tracking reference. The count includes all reachable local commits.' : ''}'
            '${paths.isEmpty ? '' : '\n\nPotentially sensitive paths\n$paths\n\nReview their contents. Git visibility follows the destination settings.'}');
    if (approved == null || !mounted) return;
    await widget.api.run(context, 'push', 'Push branch',
        {...args, ...preview, ...approved, 'confirmed': true});
  }

  Future<void> pull(GitRow remote, {required bool deploy}) async {
    final preview =
        await widget.api.read('deploy.preview', {'remote': remote['name']});
    if (!mounted) return;
    if (preview['dirty'] == true || preview['merging'] == true) {
      gitNotice(context, 'Commit or stash changes and finish any merge first.');
      return;
    }
    if (deploy &&
        (preview['to'] == null ||
            (preview['ahead'] as num? ?? 0) > 0 &&
                (preview['behind'] as num? ?? 0) > 0)) {
      gitNotice(context,
          'Fetch the configured upstream and review branch divergence first.');
      return;
    }
    final incoming = (preview['incoming'] as List)
        .map((entry) => NodeHost.map(entry)['subject'])
        .join('\n');
    final values = await networkOptions(context, remote['url'] as String,
        deploy ? 'Review deployment' : 'Pull upstream',
        fields: const {},
        flags: deploy
            ? {
                'installDependencies':
                    'Install required dependencies with lifecycle scripts disabled',
                'restartAfterSuccess': 'Start and verify the server',
                'restoreTunnel': 'Restore its configured public tunnel'
              }
            : const {},
        note: '${preview['remote']}/${preview['branch']}\nFast-forward only.'
            '${deploy ? '\nThe last fetched revision will be used.' : '\nFetch and apply the latest upstream commits.'}'
            '${incoming.isEmpty ? '' : '\n\nIncoming commits from the last fetch\n$incoming'}');
    if (values == null || !mounted) return;
    await widget.api.run(context, deploy ? 'deploy.execute' : 'pull',
        deploy ? 'Update and deploy' : 'Pull upstream', {
      ...values,
      'confirmed': true,
      'token': preview['token'],
      'remote': preview['remote'],
      'branch': preview['branch'],
      if (deploy) 'approvedTarget': preview['to'],
    });
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('Remotes'), actions: [
          IconButton(
              tooltip: 'Add remote',
              onPressed: () => act('add'),
              icon: const Icon(Icons.add)),
          IconButton(
              tooltip: 'Refresh remotes',
              onPressed: reload,
              icon: const Icon(Icons.refresh)),
        ]),
        body: GitRows(
            future: remotes,
            empty: 'Add an HTTPS remote to synchronize this repository.',
            retry: reload,
            tile: (remote) => ListTile(
                  title: Text(remote['name'].toString()),
                  subtitle: Text(remote['url'].toString()),
                  trailing: PopupMenuButton<String>(
                    tooltip: 'Remote actions',
                    onSelected: (value) => act(value, remote),
                    itemBuilder: (_) => const {
                      'fetch': 'Fetch',
                      'pull': 'Pull upstream',
                      'push': 'Preview and push',
                      'deploy': 'Update and deploy',
                      'test': 'Test HTTPS connection',
                      'credentials': 'HTTPS credentials',
                      'update': 'Change URL',
                      'rename': 'Rename remote',
                      'remove': 'Remove remote',
                    }
                        .entries
                        .map((item) => PopupMenuItem(
                            value: item.key, child: Text(item.value)))
                        .toList(),
                  ),
                )),
      );
}

Future<GitRow?> networkOptions(
  BuildContext context,
  String url,
  String title, {
  required Map<String, String> fields,
  GitRow initial = const {},
  Map<String, String> flags = const {},
  String? note,
}) async {
  const api = GitApi();
  final credentials = await api.rows('credentials.list', {'url': url});
  final account = url.startsWith('https://github.com/')
      ? await api.read('github.account.status')
      : const {};
  if (!context.mounted) return null;
  final options = <String, String>{
    for (final row in credentials)
      row['credentialRef'] as String: row['username'] as String,
    if (account['connected'] == true)
      'github:${url.substring('https://github.com/'.length).replaceFirst(RegExp(r'\.git$'), '').toLowerCase()}':
          'GitHub account (${account['login']})',
  };
  Object? credential;
  if (options.isNotEmpty) {
    credential = await showDialog<String>(
      context: context,
      builder: (context) =>
          SimpleDialog(title: const Text('HTTPS credential'), children: [
        SimpleDialogOption(
            onPressed: () => Navigator.pop(context, ''),
            child: const Text('Anonymous')),
        for (final entry in options.entries)
          SimpleDialogOption(
              onPressed: () => Navigator.pop(context, entry.key),
              child: Text(entry.value)),
      ]),
    );
    if (credential == null || !context.mounted) return null;
  }
  final values = await gitFields(context, title, 'Continue', fields,
      flags: flags, initial: initial, note: note);
  return values == null
      ? null
      : {
          ...values,
          if (credential is String && credential.isNotEmpty)
            'credentialRef': credential
        };
}

class GitCredentialsScreen extends StatefulWidget {
  const GitCredentialsScreen({super.key, required this.url});
  final String url;

  @override
  State<GitCredentialsScreen> createState() => _GitCredentialsScreenState();
}

class _GitCredentialsScreenState extends State<GitCredentialsScreen> {
  static const api = GitApi();
  late Future<List<GitRow>> credentials =
      api.rows('credentials.list', {'url': widget.url});

  void reload() => setState(
      () => credentials = api.rows('credentials.list', {'url': widget.url}));

  Future<void> edit([GitRow? row]) async {
    final values = await gitFields(
        context,
        row == null ? 'Add HTTPS credential' : 'Replace HTTPS credential',
        'Save credential',
        {'username': 'Username', 'token': 'Personal access token or password'},
        secret: {'token'},
        note: widget.url,
        initial: {'username': row?['username']});
    if (values == null) return;
    try {
      await api.call('credentials.configure', {
        ...values,
        'url': widget.url,
        'credentialRef': row?['credentialRef']
      });
      if (mounted) reload();
    } catch (failure) {
      if (mounted) gitNotice(context, errorMessage(failure));
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('HTTPS credentials'), actions: [
          IconButton(
              tooltip: 'Add scoped credential',
              icon: const Icon(Icons.add),
              onPressed: edit),
        ]),
        body: GitRows(
            future: credentials,
            empty: 'No credentials are stored for this repository URL.',
            retry: reload,
            tile: (row) => ListTile(
                  title: Text(row['username'].toString()),
                  subtitle: Text(row['token'].toString()),
                  onTap: () => edit(row),
                  trailing: IconButton(
                      tooltip: 'Delete stored credential',
                      icon: const Icon(Icons.delete_outline),
                      onPressed: () async {
                        if (!await confirmAction(
                            context,
                            'Delete stored credential?',
                            'Future Git requests can use another credential or anonymous HTTPS.',
                            'Delete credential')) return;
                        try {
                          await api.call('credentials.remove', {
                            'credentialRef': row['credentialRef'],
                            'confirmed': true
                          });
                          if (mounted) reload();
                        } catch (failure) {
                          if (mounted)
                            gitNotice(context, errorMessage(failure));
                        }
                      }),
                )),
      );
}

class GitHistoryScreen extends StatefulWidget {
  const GitHistoryScreen(
      {super.key, required this.api, this.path, this.openFile});
  final GitApi api;
  final String? path;
  final void Function(String)? openFile;

  @override
  State<GitHistoryScreen> createState() => _GitHistoryScreenState();
}

class _GitHistoryScreenState extends State<GitHistoryScreen> {
  final query = TextEditingController();
  final author = TextEditingController();
  List<GitRow> commits = [];
  int? next;
  String? failure;
  bool loading = false;
  int sequence = 0;

  @override
  void initState() {
    super.initState();
    load();
  }

  Future<void> load({bool append = false}) async {
    final ticket = ++sequence;
    setState(() {
      loading = true;
      failure = null;
    });
    try {
      final value = await widget.api
          .read(widget.path == null ? 'history' : 'fileHistory', {
        if (widget.path != null) 'path': widget.path,
        'query': query.text.trim(),
        'author': author.text.trim(),
        if (append) 'offset': next,
      });
      if (!mounted || ticket != sequence) return;
      setState(() {
        final rows = NodeHost.maps(value['commits']);
        commits = append ? [...commits, ...rows] : rows;
        next = value['nextOffset'] as int?;
      });
    } catch (issue) {
      if (mounted && ticket == sequence)
        setState(() => failure = errorMessage(issue));
    } finally {
      if (mounted && ticket == sequence) setState(() => loading = false);
    }
  }

  Future<void> filters() async {
    final values = await gitFields(context, 'Filter commit history',
        'Apply filters', {'query': 'Commit message', 'author': 'Author'},
        initial: {'query': query.text, 'author': author.text});
    if (values == null || !mounted) return;
    query.text = values['query'] as String;
    author.text = values['author'] as String;
    await load();
  }

  @override
  void dispose() {
    query.dispose();
    author.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(
            title:
                Text(widget.path == null ? 'Commit history' : 'File history'),
            actions: [
              IconButton(
                  tooltip: 'Search and filter history',
                  onPressed: filters,
                  icon: const Icon(Icons.filter_list)),
            ]),
        body: Column(children: [
          if (widget.path != null)
            Padding(
                padding: const EdgeInsets.all(12), child: Text(widget.path!)),
          if (query.text.isNotEmpty || author.text.isNotEmpty)
            Padding(
                padding: const EdgeInsets.all(12),
                child: Text([query.text, author.text]
                    .where((s) => s.isNotEmpty)
                    .join(' · '))),
          if (failure != null) ErrorNotice(failure!, retry: load),
          if (loading) const LinearProgressIndicator(),
          Expanded(
              child: commits.isEmpty && !loading
                  ? const Center(child: Text('No matching commits'))
                  : ListView.builder(
                      padding: const EdgeInsets.symmetric(horizontal: 16),
                      itemCount: commits.length + (next == null ? 0 : 1),
                      itemBuilder: (context, index) {
                        if (index == commits.length) {
                          return TextButton(
                              onPressed:
                                  loading ? null : () => load(append: true),
                              child: const Text('Load older commits'));
                        }
                        final row = commits[index];
                        final hash = row['hash'] as String;
                        return ListTile(
                          title: Text(row['subject'].toString()),
                          subtitle: Text(
                              '${hash.substring(0, 12)} · ${row['author']}\n${row['date']}'
                              '${row['refs'] == '' ? '' : '\n${row['refs']}'}'),
                          trailing: IconButton(
                              tooltip: 'Copy commit hash',
                              icon: const Icon(Icons.copy),
                              onPressed: () =>
                                  Clipboard.setData(ClipboardData(text: hash))),
                          onTap: () => gitPage<void>(
                              context,
                              _CommitDetails(
                                  api: widget.api,
                                  hash: hash,
                                  path: widget.path,
                                  openFile: widget.openFile)),
                        );
                      },
                    )),
        ]),
      );
}

class _CommitDetails extends StatefulWidget {
  const _CommitDetails(
      {required this.api, required this.hash, this.path, this.openFile});
  final GitApi api;
  final String hash;
  final String? path;
  final void Function(String)? openFile;

  @override
  State<_CommitDetails> createState() => _CommitDetailsState();
}

class _CommitDetailsState extends State<_CommitDetails> {
  late final request =
      widget.api.read('commitDetails', {'revision': widget.hash});

  void diff([String? path]) => gitPage<void>(
      context,
      GitDiffScreen(
        api: widget.api,
        title: path ?? 'Commit diff',
        args: {
          'mode': 'commit',
          'revision': widget.hash,
          if (path != null) 'path': path,
        },
        openFile: widget.openFile,
      ));

  Future<void> previous(String path) async {
    try {
      final file = await widget.api
          .read('fileRevision', {'path': path, 'revision': widget.hash});
      if (!mounted) return;
      if (file['available'] != true || file['binary'] == true) {
        gitNotice(
            context,
            file['binary'] == true
                ? 'This revision is binary.'
                : 'The file is absent at this revision.');
        return;
      }
      await gitPage<void>(
          context,
          GitTextScreen(
              title: path,
              text:
                  '${file['text']}${file['truncated'] == true ? '\n\nPreview limit reached' : ''}'));
    } catch (failure) {
      if (mounted) gitNotice(context, errorMessage(failure));
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: Text(widget.hash.substring(0, 12)), actions: [
          IconButton(
              tooltip: 'Copy commit hash',
              icon: const Icon(Icons.copy),
              onPressed: () =>
                  Clipboard.setData(ClipboardData(text: widget.hash))),
        ]),
        body: FutureBuilder<GitRow>(
            future: request,
            builder: (context, snapshot) {
              if (snapshot.hasError)
                return PageList(
                    children: [ErrorNotice(errorMessage(snapshot.error!))]);
              if (!snapshot.hasData)
                return const Center(child: CircularProgressIndicator());
              final row = snapshot.data!;
              final changes = NodeHost.maps(row['changes']);
              return CustomScrollView(slivers: [
                SliverPadding(
                    padding: const EdgeInsets.all(16),
                    sliver: SliverList.list(children: [
                      SelectableText(row['message'].toString(),
                          style: Theme.of(context).textTheme.titleLarge),
                      Text('${row['author']} · ${row['date']}'),
                      if ((row['parents'] as String).isNotEmpty)
                        SelectableText('Parents ${row['parents']}'),
                      Wrap(spacing: 8, children: [
                        OutlinedButton(
                            onPressed: diff,
                            child: const Text('View commit diff')),
                        if (widget.path != null)
                          OutlinedButton(
                              onPressed: () => previous(widget.path!),
                              child: const Text('Open file at this revision')),
                      ]),
                      const SectionTitle('Changed files'),
                    ])),
                SliverList.builder(
                    itemCount: changes.length,
                    itemBuilder: (_, index) {
                      final change = changes[index];
                      final path = change['path'] as String;
                      return ListTile(
                          title: Text(path),
                          subtitle: Text(
                              '${change['kind']}${change['originalPath'] == null ? '' : ' · ${change['originalPath']}'}'),
                          trailing: IconButton(
                              tooltip: 'View file at this revision',
                              icon: const Icon(Icons.history),
                              onPressed: () => previous(path)),
                          onTap: () => diff(path));
                    }),
              ]);
            }),
      );
}

class GitConflictScreen extends StatefulWidget {
  const GitConflictScreen(
      {super.key,
      required this.api,
      required this.path,
      required this.openFile});
  final GitApi api;
  final String path;
  final void Function(String) openFile;

  @override
  State<GitConflictScreen> createState() => _GitConflictScreenState();
}

class _GitConflictScreenState extends State<GitConflictScreen> {
  late final request = load();
  String selected = 'worktree';

  Future<GitRow> load() async {
    final status = await widget.api.read('status');
    final data = await widget.api.read('conflict.read', {'path': widget.path});
    return {...data, 'token': status['token']};
  }

  Future<void> resolve(String resolution, String label, GitRow versions) async {
    final message = resolution == 'edited'
        ? 'Stage the saved resolution after checking for conflict markers.'
        : 'Replace the worktree version with the selected side. Any manual changes in the saved file will be replaced.';
    if (!await confirmAction(context, label, message, label)) return;
    if (!mounted) return;
    try {
      final result = await widget.api
          .run(context, 'conflict.resolve', 'Resolve conflict', {
        'path': widget.path,
        'resolution': resolution,
        'token': versions['token'],
        'confirmed': true,
      });
      if (mounted && result != null) Navigator.pop(context);
    } catch (failure) {
      if (mounted) gitNotice(context, errorMessage(failure));
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('Resolve conflict')),
        body: FutureBuilder<GitRow>(
            future: request,
            builder: (context, snapshot) {
              if (snapshot.hasError)
                return PageList(
                    children: [ErrorNotice(errorMessage(snapshot.error!))]);
              if (!snapshot.hasData)
                return const Center(child: CircularProgressIndicator());
              final data = snapshot.data!;
              final version = NodeHost.map(data[selected] ?? {});
              return PageList(children: [
                SelectableText(widget.path),
                Wrap(spacing: 8, children: [
                  for (final entry in const {
                    'worktree': 'Saved file',
                    'current': 'Current',
                    'incoming': 'Incoming',
                    'base': 'Base'
                  }.entries)
                    ChoiceChip(
                        label: Text(entry.value),
                        selected: selected == entry.key,
                        onSelected: (_) =>
                            setState(() => selected = entry.key)),
                ]),
                if (version['truncated'] == true)
                  const Text('Preview limit reached'),
                SelectableText(
                    version['text']?.toString() ??
                        (version['binary'] == true
                            ? 'Binary version'
                            : 'File absent or preview unavailable'),
                    style: const TextStyle(fontFamily: 'monospace')),
                const SizedBox(height: 18),
                Wrap(spacing: 8, runSpacing: 8, children: [
                  OutlinedButton(
                      onPressed: () =>
                          resolve('current', 'Accept current', data),
                      child: const Text('Accept current')),
                  OutlinedButton(
                      onPressed: () =>
                          resolve('incoming', 'Accept incoming', data),
                      child: const Text('Accept incoming')),
                  OutlinedButton(
                      onPressed: () => widget.openFile(widget.path),
                      child: const Text('Edit resolution')),
                  FilledButton(
                      onPressed: () => resolve('edited', 'Mark resolved', data),
                      child: const Text('Mark resolved')),
                ]),
              ]);
            }),
      );
}

class GitStashScreen extends StatefulWidget {
  const GitStashScreen({super.key, required this.api});
  final GitApi api;

  @override
  State<GitStashScreen> createState() => _GitStashScreenState();
}

class _GitStashScreenState extends State<GitStashScreen> {
  late Future<List<GitRow>> stashes = widget.api.rows('stash.list');

  void reload() => setState(() => stashes = widget.api.rows('stash.list'));

  Future<void> act(String method, [GitRow row = const {}]) async {
    try {
      final state = await widget.api.read('status');
      if (!mounted) return;
      final label = '${readableState(method)} stash';
      final options = method == 'create'
          ? await gitFields(
              context, label, label, {'message': 'Stash description'},
              flags: {
                'includeUntracked': 'Include untracked files',
                'confirmSensitive': 'Allow recognized sensitive files'
              },
              note:
                  'Stashing records tracked changes. Untracked files require opt-in, and ignored files stay in the worktree.')
          : await confirmAction(
                  context,
                  label,
                  method == 'delete'
                      ? 'Delete this stash permanently.'
                      : '$label on the current branch.',
                  label)
              ? <String, dynamic>{}
              : null;
      if (options == null || !mounted) return;
      await widget.api.run(context, 'stash.$method', label,
          {...row, ...options, 'token': state['token'], 'confirmed': true});
      if (mounted) reload();
    } catch (failure) {
      if (mounted) gitNotice(context, errorMessage(failure));
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('Stashes'), actions: [
          IconButton(
              tooltip: 'Create stash',
              icon: const Icon(Icons.add),
              onPressed: () => act('create')),
        ]),
        body: GitRows(
            future: stashes,
            empty: 'No stashes',
            retry: reload,
            tile: (row) => ListTile(
                  title: Text(row['message'].toString()),
                  subtitle: Text(row['ref'].toString()),
                  onTap: () => gitPage<void>(
                      context,
                      GitDiffScreen(
                          api: widget.api,
                          title: 'Stash diff',
                          method: 'stash.diff',
                          args: row)),
                  trailing: PopupMenuButton<String>(
                    tooltip: 'Stash actions',
                    onSelected: (method) => act(method, row),
                    itemBuilder: (_) => const [
                      PopupMenuItem(value: 'apply', child: Text('Apply')),
                      PopupMenuItem(
                          value: 'pop', child: Text('Apply and drop')),
                      PopupMenuItem(
                          value: 'delete', child: Text('Delete stash')),
                    ],
                  ),
                )),
      );
}

class GitOperationHistory extends StatefulWidget {
  const GitOperationHistory({super.key, required this.api});
  final GitApi api;

  @override
  State<GitOperationHistory> createState() => _GitOperationHistoryState();
}

class _GitOperationHistoryState extends State<GitOperationHistory> {
  late Future<List<GitRow>> history = widget.api.rows('operations.history');

  void reload() =>
      setState(() => history = widget.api.rows('operations.history'));

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('Git operations'), actions: [
          IconButton(
              tooltip: 'Refresh operations',
              icon: const Icon(Icons.refresh),
              onPressed: reload),
        ]),
        body: GitRows(
            future: history,
            empty: 'No recorded Git operations',
            retry: reload,
            tile: (row) => ListTile(
                  title: Text(readableState(row['operation'])),
                  subtitle: Text(
                      '${readableState(row['state'])} · ${DateTime.fromMillisecondsSinceEpoch(row['startedAt'] as int).toLocal()}'),
                  onTap: () async {
                    if (row['completedAt'] == null) {
                      await widget.api
                          .watch(context, row, readableState(row['operation']));
                      if (mounted) reload();
                      return;
                    }
                    if (!mounted) return;
                    await gitPage<void>(
                        context,
                        GitTextScreen(
                            title: readableState(row['operation']),
                            text: [
                              'State ${readableState(row['state'])}',
                              if (row['reference'] != null)
                                'Reference ${row['reference']}',
                              if (row['previous'] != null)
                                'Previous revision ${row['previous']}',
                              if (row['head'] != null)
                                'Resulting revision ${row['head']}',
                              if (row['durationMs'] != null)
                                'Duration ${row['durationMs']} ms',
                              if (row['exitStatus'] != null)
                                'Exit status ${row['exitStatus']}',
                              if (row['errorCode'] != null) row['errorCode'],
                              if (row['message'] != null) row['message'],
                              for (final step
                                  in NodeHost.map(row['steps'] ?? {}).entries)
                                '${step.key} · ${readableState(step.value)}',
                            ].join('\n')));
                  },
                )),
      );
}

class GitRows extends StatelessWidget {
  const GitRows(
      {super.key,
      required this.future,
      required this.empty,
      required this.retry,
      required this.tile});
  final Future<List<GitRow>> future;
  final String empty;
  final VoidCallback retry;
  final Widget Function(GitRow) tile;

  @override
  Widget build(BuildContext context) => FutureBuilder<List<GitRow>>(
      future: future,
      builder: (context, snapshot) {
        if (snapshot.hasError)
          return PageList(children: [
            ErrorNotice(errorMessage(snapshot.error!), retry: retry)
          ]);
        if (!snapshot.hasData)
          return const Center(child: CircularProgressIndicator());
        final rows = snapshot.data!;
        if (rows.isEmpty) return PageList(children: [Text(empty)]);
        final width = MediaQuery.sizeOf(context).width;
        final margin = width > 820 ? (width - 780) / 2 : 12.0;
        return ListView.builder(
          padding: EdgeInsets.symmetric(horizontal: margin),
          itemCount: rows.length,
          itemBuilder: (_, index) => tile(rows[index]),
        );
      });
}
