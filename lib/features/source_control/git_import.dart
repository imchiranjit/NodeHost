import 'package:flutter/material.dart';

import '../../core/ui.dart';
import '../../platform.dart';
import '../project_settings/launch_screen.dart';
import 'git_api.dart';
import 'git_management.dart';

class GitImportScreen extends StatefulWidget {
  const GitImportScreen({super.key, this.repository, this.empty = false});
  final GitRow? repository;
  final bool empty;

  @override
  State<GitImportScreen> createState() => _GitImportScreenState();
}

class _GitImportScreenState extends State<GitImportScreen> {
  static const api = GitApi();
  late final url =
      TextEditingController(text: widget.repository?['url'] as String? ?? '');
  late final branch =
      TextEditingController(text: widget.repository?['ref'] as String? ?? '');
  late final name =
      TextEditingController(text: widget.repository?['name'] as String? ?? '');
  final workdir = TextEditingController(text: '.');
  final depth = TextEditingController(text: '1');
  bool shallow = true, busy = false;
  String? error;

  Future<void> credentialSettings() async {
    try {
      await api.rows('credentials.list', {'url': url.text.trim()});
      if (mounted)
        await gitPage<void>(
            context, GitCredentialsScreen(url: url.text.trim()));
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> prepare() async {
    if (busy) return;
    final cloneDepth = int.tryParse(depth.text);
    if (!widget.empty &&
        shallow &&
        (cloneDepth == null || cloneDepth < 1 || cloneDepth > 1000)) {
      setState(() => error = 'Enter a clone depth between 1 and 1,000.');
      return;
    }
    setState(() {
      busy = true;
      error = null;
    });
    try {
      final options = widget.empty
          ? const <String, dynamic>{}
          : await networkOptions(context, url.text.trim(), 'Clone repository',
              fields: const {},
              note:
                  'Source files are imported for review. The server stays stopped until you start it.');
      if (options == null || !mounted) return;
      final result = await api.run(context, widget.empty ? 'empty' : 'clone',
          widget.empty ? 'Prepare project' : 'Clone Git repository', {
        ...options,
        if (!widget.empty) 'url': url.text.trim(),
        if (!widget.empty && branch.text.trim().isNotEmpty)
          'branch': branch.text.trim(),
        if (!widget.empty && shallow) 'depth': cloneDepth,
        'workingDirectory': widget.empty ? '.' : workdir.text.trim(),
      });
      if (result == null || !mounted) return;
      await configure(NodeHost.map(result['result']));
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> resume() async {
    if (busy) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      final candidates = await api.rows('clone.pending');
      if (!mounted) return;
      if (candidates.isEmpty) {
        setState(() => error =
            'There are no completed imports waiting for configuration.');
        return;
      }
      final id = await showDialog<String>(
        context: context,
        builder: (context) => SimpleDialog(
          title: const Text('Resume staged import'),
          children: [
            for (final stage in candidates)
              SimpleDialogOption(
                onPressed: () => Navigator.pop(context, stage['inspectionId']),
                child: Text(stage['operation'] == 'EMPTY'
                    ? 'New local project'
                    : stage['reference'].toString()),
              ),
          ],
        ),
      );
      if (id != null && mounted)
        await configure(await api.read('clone.inspect', {'inspectionId': id}));
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> configure(GitRow metadata) async {
    final inspection = metadata['inspectionId'] as String;
    while (metadata['packageFound'] != true && mounted) {
      final selected = await gitFields(
        context,
        'Locate package.json',
        'Inspect folder',
        {'workingDirectory': 'Working directory within the repository'},
        initial: {'workingDirectory': metadata['workingDirectory']},
        note:
            'Select the Node.js app directory to detect available launch scripts.',
      );
      if (selected == null) {
        await api.call('clone.discard', {'inspectionId': inspection});
        return;
      }
      metadata = await api
          .read('clone.inspect', {'inspectionId': inspection, ...selected});
    }
    if (!mounted) return;
    final settings = await gitPage<GitRow>(
        context,
        LaunchScreen(
          project: {
            ...metadata,
            if (name.text.trim().isNotEmpty) 'name': name.text.trim()
          },
          importing: true,
          installInitially: false,
        ));
    if (settings == null) {
      await api.call('clone.discard', {'inspectionId': inspection});
      return;
    }
    final id = await api.call(
            'clone.commit', {'inspectionId': inspection, 'config': settings})
        as String;
    if (!mounted) return;
    Navigator.pop(context, {
      'id': id,
      'install':
          settings['install'] == true && metadata['hasDependencies'] == true
    });
  }

  @override
  void dispose() {
    for (final controller in [url, branch, name, workdir, depth]) {
      controller.dispose();
    }
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(
            title: Text(widget.empty
                ? 'Initialize empty project'
                : 'Clone Git repository'),
            actions: [
              IconButton(
                tooltip: 'Resume staged import',
                icon: const Icon(Icons.restore),
                onPressed: busy ? null : resume,
              ),
              IconButton(
                  tooltip: 'Git import history',
                  icon: const Icon(Icons.history),
                  onPressed: busy
                      ? null
                      : () => gitPage<void>(
                          context, const GitOperationHistory(api: api))),
            ]),
        body: PageList(children: [
          if (error != null) ErrorNotice(error!),
          if (!widget.empty) ...[
            TextField(
                controller: url,
                enabled: !busy,
                keyboardType: TextInputType.url,
                autocorrect: false,
                decoration:
                    const InputDecoration(labelText: 'Repository HTTPS URL')),
            Align(
                alignment: Alignment.centerLeft,
                child: TextButton(
                    onPressed: busy ? null : credentialSettings,
                    child: const Text('Manage HTTPS credentials'))),
          ],
          TextField(
              controller: name,
              enabled: !busy,
              decoration:
                  const InputDecoration(labelText: 'Project name (optional)')),
          if (!widget.empty) ...[
            TextField(
                controller: branch,
                enabled: !busy,
                decoration: const InputDecoration(
                    labelText: 'Branch or tag (optional)')),
            TextField(
                controller: workdir,
                enabled: !busy,
                decoration: const InputDecoration(
                    labelText: 'Project working directory')),
            SwitchListTile(
                contentPadding: EdgeInsets.zero,
                title: const Text('Shallow clone'),
                value: shallow,
                onChanged:
                    busy ? null : (value) => setState(() => shallow = value)),
            if (shallow)
              TextField(
                  controller: depth,
                  enabled: !busy,
                  keyboardType: TextInputType.number,
                  decoration: const InputDecoration(labelText: 'Clone depth')),
          ],
          const SizedBox(height: 20),
          FilledButton.icon(
              onPressed: busy ? null : prepare,
              icon: Icon(widget.empty
                  ? Icons.create_new_folder_outlined
                  : Icons.download_outlined),
              label:
                  Text(widget.empty ? 'Prepare project' : 'Clone repository')),
        ]),
      );
}

class GitHubScreen extends StatefulWidget {
  const GitHubScreen({super.key, this.selectRepository = false});
  final bool selectRepository;

  @override
  State<GitHubScreen> createState() => _GitHubScreenState();
}

class _GitHubScreenState extends State<GitHubScreen> {
  static const api = GitApi();
  final search = TextEditingController();
  GitRow? account;
  List<GitRow> repositories = [];
  int? next;
  String query = '', visibility = 'all';
  String? error;
  bool loading = false, accountBusy = false;
  int generation = 0;

  @override
  void initState() {
    super.initState();
    refreshAccount();
  }

  Future<void> refreshAccount({bool remote = false}) async {
    if (accountBusy) return;
    setState(() => accountBusy = true);
    try {
      final row = await api.read('github.account.status', {'refresh': remote});
      if (!mounted) return;
      setState(() {
        account = row;
        error = null;
      });
      if (widget.selectRepository && row['connected'] == true) await load();
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => accountBusy = false);
    }
  }

  Future<void> connect() async {
    final values = await gitFields(context, 'Connect GitHub', 'Verify token',
        {'token': 'Personal access token'},
        secret: {'token'},
        note:
            'Use a fine-grained token scoped to the repositories you need. Choose read-only Contents access for cloning.');
    if (values == null || !mounted) return;
    setState(() {
      accountBusy = true;
      error = null;
    });
    try {
      final row = await api.read('github.account.connect', values);
      if (!mounted) return;
      setState(() => account = row);
      if (widget.selectRepository) await load();
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    } finally {
      if (mounted) setState(() => accountBusy = false);
    }
  }

  Future<void> disconnect() async {
    if (!await confirmAction(
        context,
        'Disconnect GitHub?',
        'Remove the encrypted GitHub token from NodeHost.',
        'Disconnect')) return;
    try {
      await api.call('github.account.disconnect', {'confirmed': true});
      if (!mounted) return;
      generation++;
      setState(() {
        account = {'connected': false};
        repositories = [];
        next = null;
        loading = false;
        error = null;
      });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> load({bool append = false}) async {
    final ticket = ++generation;
    setState(() {
      loading = true;
      error = null;
    });
    try {
      final result = await api.read(
          query.isEmpty
              ? 'github.repositories.list'
              : 'github.repositories.search',
          {
            if (query.isNotEmpty) 'query': query,
            'visibility': visibility,
            if (append) 'page': next
          });
      if (!mounted || ticket != generation) return;
      setState(() {
        final items = NodeHost.maps(result['items']);
        repositories = append ? [...repositories, ...items] : items;
        next = result['nextPage'] as int?;
      });
    } catch (failure) {
      if (mounted && ticket == generation)
        setState(() => error = errorMessage(failure));
    } finally {
      if (mounted && ticket == generation) setState(() => loading = false);
    }
  }

  Future<void> create() async {
    final values = await gitFields(
        context,
        'Create GitHub repository',
        'Review repository',
        {
          'owner': 'Account or organization',
          'name': 'Repository name',
          'description': 'Description'
        },
        flags: {'public': 'Make this repository public'},
        initial: {'owner': account?['login']},
        note:
            'Creates an empty GitHub repository. Source is uploaded separately from a project’s Push action.');
    if (values == null || !mounted) return;
    final isPublic = values['public'] == true;
    if (!await confirmAction(
        context,
        'Create empty repository?',
        '${values['owner']}/${values['name']} will be ${isPublic ? 'public' : 'private'}. No local project files are included.',
        'Create repository')) return;
    try {
      final created = await api.read('github.repositories.create', {
        ...values,
        'private': !isPublic,
        'confirmed': true,
        'confirmPublic': isPublic
      });
      if (mounted) gitNotice(context, 'Created ${created['fullName']}');
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> select(GitRow repo) async {
    final ref = await gitPage<String>(context, _GitHubRefScreen(repo: repo));
    if (mounted && ref != null)
      Navigator.pop(context, {...repo, if (ref.isNotEmpty) 'ref': ref});
  }

  @override
  void dispose() {
    search.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final connected = account?['connected'] == true;
    return Scaffold(
      appBar: AppBar(
          title: Text(widget.selectRepository
              ? 'Import from GitHub'
              : 'GitHub account')),
      body: CustomScrollView(slivers: [
        SliverPadding(
            padding: const EdgeInsets.all(16),
            sliver: SliverList.list(children: [
              if (error != null) ErrorNotice(error!),
              if (accountBusy || loading) const LinearProgressIndicator(),
              if (connected)
                Text('Connected as ${account?['login']}',
                    style: Theme.of(context).textTheme.titleMedium),
              Wrap(spacing: 8, runSpacing: 8, children: [
                if (connected) ...[
                  TextButton(
                      onPressed: accountBusy
                          ? null
                          : () => refreshAccount(remote: true),
                      child: const Text('Verify access')),
                  TextButton(
                      onPressed: accountBusy ? null : connect,
                      child: const Text('Replace token')),
                  TextButton(
                      onPressed: accountBusy ? null : disconnect,
                      child: const Text('Disconnect')),
                  if (!widget.selectRepository)
                    OutlinedButton(
                        onPressed: accountBusy ? null : create,
                        child: const Text('Create repository')),
                ] else
                  FilledButton(
                      onPressed: accountBusy ? null : connect,
                      child: const Text('Connect GitHub')),
              ]),
              if (widget.selectRepository) ...[
                const SectionTitle('Repositories'),
                TextField(
                    controller: search,
                    textInputAction: TextInputAction.search,
                    onSubmitted: (_) {
                      query = search.text.trim();
                      if (query.isNotEmpty || connected) load();
                    },
                    decoration: InputDecoration(
                        labelText: 'Search GitHub repositories',
                        suffixIcon: IconButton(
                            tooltip: 'Search repositories',
                            icon: const Icon(Icons.search),
                            onPressed: () {
                              query = search.text.trim();
                              if (query.isNotEmpty || connected) load();
                            }))),
                Wrap(spacing: 8, children: [
                  for (final name in [
                    'all',
                    'public',
                    if (connected) 'private'
                  ])
                    ChoiceChip(
                        label: Text(readableState(name)),
                        selected: visibility == name,
                        onSelected: (_) {
                          setState(() => visibility = name);
                          if (query.isNotEmpty || connected) load();
                        }),
                ]),
                if (!loading && repositories.isEmpty)
                  Text(connected || query.isNotEmpty
                      ? 'No repositories to show'
                      : 'Search public repositories or connect to browse your account.'),
              ],
            ])),
        if (widget.selectRepository)
          SliverList.builder(
              itemCount: repositories.length + (next == null ? 0 : 1),
              itemBuilder: (context, index) {
                if (index == repositories.length)
                  return TextButton(
                      onPressed: loading ? null : () => load(append: true),
                      child: const Text('Load more repositories'));
                final row = repositories[index];
                return ListTile(
                  leading: Icon(row['private'] == true
                      ? Icons.lock_outline
                      : Icons.public),
                  title: Text(row['fullName'].toString()),
                  subtitle: Text(row['description']?.toString() ?? ''),
                  onTap: () => select(row),
                );
              }),
      ]),
    );
  }
}

class _GitHubRefScreen extends StatefulWidget {
  const _GitHubRefScreen({required this.repo});
  final GitRow repo;

  @override
  State<_GitHubRefScreen> createState() => _GitHubRefScreenState();
}

class _GitHubRefScreenState extends State<_GitHubRefScreen> {
  static const api = GitApi();
  List<GitRow> refs = [];
  int? next;
  bool tags = false, loading = false;
  String? error;
  int generation = 0;

  @override
  void initState() {
    super.initState();
    load();
  }

  Future<void> load({bool append = false}) async {
    final ticket = ++generation;
    setState(() {
      loading = true;
      error = null;
      if (!append) refs = [];
    });
    try {
      final page = await api.read(
          tags ? 'github.repositories.tags' : 'github.repositories.branches', {
        'owner': widget.repo['owner'],
        'repository': widget.repo['name'],
        if (append) 'page': next,
      });
      if (!mounted || generation != ticket) return;
      setState(() {
        refs = [...refs, ...NodeHost.maps(page['items'])];
        next = page['nextPage'] as int?;
      });
    } catch (failure) {
      if (mounted && generation == ticket)
        setState(() => error = errorMessage(failure));
    } finally {
      if (mounted && generation == ticket) setState(() => loading = false);
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: Text(widget.repo['fullName'].toString())),
        body: Column(children: [
          Wrap(spacing: 8, children: [
            for (final value in [false, true])
              ChoiceChip(
                  label: Text(value ? 'Tags' : 'Branches'),
                  selected: tags == value,
                  onSelected: (_) {
                    setState(() {
                      tags = value;
                      next = null;
                    });
                    load();
                  }),
          ]),
          OutlinedButton(
              onPressed: () => Navigator.pop(context, ''),
              child: const Text('Use default branch')),
          if (loading) const LinearProgressIndicator(),
          if (error != null) ErrorNotice(error!, retry: load),
          Expanded(
              child: ListView.builder(
                  itemCount: refs.length + (next == null ? 0 : 1),
                  itemBuilder: (_, index) {
                    if (index == refs.length)
                      return TextButton(
                          onPressed: loading ? null : () => load(append: true),
                          child: const Text('Load more references'));
                    final ref = refs[index]['name'] as String;
                    return ListTile(
                        title: Text(ref),
                        onTap: () => Navigator.pop(context, ref));
                  })),
        ]),
      );
}
