part of 'package_manager_screen.dart';

class _InstalledScreen extends StatefulWidget {
  const _InstalledScreen({required this.api});
  final PackageApi api;
  @override
  State<_InstalledScreen> createState() => _InstalledState();
}

class _InstalledState extends State<_InstalledScreen> {
  List<InstalledPackage>? packages;
  final selected = <String>{};
  String? error;
  String filter = '', category = 'ALL', order = 'Category';
  bool missingOnly = false, workspaces = false, hasModules = false;
  List<String> problems = [];
  Set<String>? outdated;

  @override
  void initState() {
    super.initState();
    refresh();
  }

  Future<void> refresh() async {
    try {
      final result = await widget.api.data('listInstalled');
      if (mounted)
        setState(() {
          packages = _rows(result['items']).map(InstalledPackage.new).toList();
          workspaces = result['workspaces'] == true;
          hasModules = result['nodeModulesPresent'] == true;
          problems = _strings(result['problems']);
          error = null;
        });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> markUpdates() async {
    try {
      final rows = await widget.api.list('listOutdated');
      if (mounted)
        setState(
            () => outdated = rows.map((row) => row['name'] as String).toSet());
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> remove(List<InstalledPackage> rows) async {
    final names = rows.map((item) => item.name).toSet();
    await _change(context, widget.api, 'uninstall',
        selected: names.map(PackageSelection.new).toList(),
        summary: rows
            .map((item) => '${item.name} · ${readableState(item.category)}')
            .toSet()
            .join('\n'));
    if (!mounted) return;
    setState(selected.clear);
    await refresh();
  }

  @override
  Widget build(BuildContext context) {
    final matching = (packages ?? [])
        .where((p) =>
            (category == 'ALL' || category == p.category) &&
            p.name.contains(filter) &&
            (!missingOnly || p.status == 'MISSING' || p.status == 'INVALID'))
        .toList();
    const groups = [
      'PRODUCTION',
      'DEVELOPMENT',
      'OPTIONAL',
      'PEER',
      'TRANSITIVE'
    ];
    matching.sort((a, b) {
      if (order == 'Category' && a.category != b.category) {
        return groups.indexOf(a.category).compareTo(groups.indexOf(b.category));
      }
      return a.name.compareTo(b.name);
    });
    final sections = <Object>[];
    String? last;
    for (final item in matching) {
      if (order == 'Category' && last != item.category)
        sections.add(item.category);
      sections.add(item);
      last = item.category;
    }
    return Scaffold(
      appBar: AppBar(title: const Text('Installed packages'), actions: [
        IconButton(
            onPressed: refresh,
            tooltip: 'Refresh installed packages',
            icon: const Icon(Icons.refresh)),
      ]),
      body: Column(children: [
        _field(context,
            label: 'Filter installed packages',
            onChanged: (value) => setState(() => filter = value.toLowerCase())),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16),
          child: Wrap(spacing: 12, runSpacing: 4, children: [
            DropdownButton<String>(
                value: category,
                items: ['ALL', ...groups]
                    .map((group) => DropdownMenuItem(
                        value: group,
                        child: Text(group == 'ALL'
                            ? 'All categories'
                            : readableState(group))))
                    .toList(),
                onChanged: (group) => setState(() => category = group!)),
            DropdownButton<String>(
                value: order,
                items: ['Category', 'Name']
                    .map((mode) => DropdownMenuItem(
                        value: mode, child: Text('Sort by $mode')))
                    .toList(),
                onChanged: (mode) => setState(() => order = mode!)),
            FilterChip(
                label: const Text('Missing or invalid'),
                selected: missingOnly,
                onSelected: (value) => setState(() => missingOnly = value)),
            TextButton(
                onPressed: markUpdates,
                child: const Text('Check update status')),
            if (selected.isNotEmpty)
              FilledButton.tonal(
                  onPressed: () => remove(packages!
                      .where((row) => row.direct && selected.contains(row.name))
                      .toList()),
                  child: Text('Remove ${selected.length} selected')),
          ]),
        ),
        if (error != null) ErrorNotice(error!, retry: refresh),
        if (packages != null && !hasModules)
          const Padding(
              padding: EdgeInsets.all(8),
              child: Text(
                  'node_modules is missing. Install dependencies to populate it.')),
        if (workspaces) const Text('Workspace dependencies are read-only.'),
        if (problems.isNotEmpty && hasModules)
          Text('${problems.length} npm dependency problems'),
        Expanded(
          child: packages == null && error == null
              ? _loading('Reading installed packages')
              : matching.isEmpty
                  ? const Center(child: Text('No packages match this view.'))
                  : _PackageList(
                      length: sections.length,
                      item: (context, index) {
                        final row = sections[index];
                        if (row is String)
                          return SectionTitle(readableState(row));
                        final item = row as InstalledPackage;
                        return ListTile(
                          leading: item.direct && !workspaces
                              ? Checkbox(
                                  semanticLabel: 'Select ${item.name}',
                                  value: selected.contains(item.name),
                                  onChanged: (checked) => setState(() {
                                    if (checked == true && selected.length < 50)
                                      selected.add(item.name);
                                    if (checked == false)
                                      selected.remove(item.name);
                                  }),
                                )
                              : null,
                          title: Text(item.name),
                          subtitle: Text([
                            readableState(item.status),
                            if (item.installed != null)
                              'Installed ${item.installed}',
                            if (item.declared != null)
                              'Declared ${item.declared}',
                            if (item.locked != null) 'Locked ${item.locked}',
                            if (outdated?.contains(item.name) == true)
                              'Outdated',
                            if (item.deprecated != null) 'Deprecated',
                          ].join(' · ')),
                          trailing: item.direct && !workspaces
                              ? IconButton(
                                  onPressed: () => remove([item]),
                                  icon: const Icon(Icons.delete_outline),
                                  tooltip: 'Uninstall ${item.name}',
                                )
                              : null,
                          onTap: () => _open(context,
                              _DetailsScreen(api: widget.api, name: item.name)),
                        );
                      }),
        ),
      ]),
    );
  }
}

class _UpdatesScreen extends StatefulWidget {
  const _UpdatesScreen({required this.api});
  final PackageApi api;
  @override
  State<_UpdatesScreen> createState() => _UpdatesState();
}

class _UpdatesState extends State<_UpdatesScreen> {
  List<PackageData>? updates;
  final selected = <String>{};
  String? error;

  @override
  void initState() {
    super.initState();
    refresh();
  }

  Future<void> refresh() async {
    try {
      final result = await widget.api.list('listOutdated');
      if (mounted)
        setState(() {
          updates = result;
          selected.retainAll(result.map((item) => item['name']));
          error = null;
        });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> update(List<PackageData> rows) async {
    await _change(context, widget.api, 'update',
        selected:
            rows.map((row) => PackageSelection(row['name'] as String)).toList(),
        summary: rows
            .map((row) =>
                '${row['name']} · ${row['installed'] ?? 'Missing'} → ${row['wanted']}')
            .join('\n'));
    if (mounted) await refresh();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(
          title: const Text('Package updates'),
          leading: BackButton(
              onPressed: () => Navigator.pop(context, updates?.length)),
          actions: [
            IconButton(
                onPressed: refresh,
                tooltip: 'Refresh updates',
                icon: const Icon(Icons.refresh))
          ],
        ),
        body: Column(children: [
          if (error != null) ErrorNotice(error!, retry: refresh),
          if (selected.isNotEmpty)
            FilledButton.tonal(
                onPressed: () => update(updates!
                    .where((row) => selected.contains(row['name']))
                    .toList()),
                child: Text('Update ${selected.length} selected')),
          Expanded(
            child: updates == null && error == null
                ? _loading('Checking the registry for updates')
                : (updates?.isEmpty ?? true)
                    ? const Center(
                        child: Text('No outdated packages were reported.'))
                    : _PackageList(
                        length: updates!.length,
                        item: (context, index) {
                          final row = updates![index];
                          final name = row['name'] as String;
                          final canUpdate = row['wantedMajor'] != true &&
                              row['wanted'] != row['installed'] &&
                              row['declared'] != null;
                          return Card(
                              child: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                ListTile(
                                  leading: canUpdate
                                      ? Checkbox(
                                          value: selected.contains(name),
                                          semanticLabel: 'Select $name',
                                          onChanged: (value) => setState(() {
                                                if (value == true &&
                                                    selected.length < 50)
                                                  selected.add(name);
                                                if (value == false)
                                                  selected.remove(name);
                                              }))
                                      : null,
                                  title: Text(name),
                                  subtitle: Text(
                                      'Installed ${row['installed'] ?? 'Missing'} · Wanted ${row['wanted'] ?? 'Unknown'} · Latest ${row['latest'] ?? 'Unknown'}'
                                      '${row['latestChange'] == null ? '' : '\n${readableState(row['latestChange'])} release'}'
                                      '${row['wantedMajor'] == true ? '\nWanted version requires explicit major upgrade' : ''}'),
                                ),
                                Padding(
                                    padding:
                                        const EdgeInsets.fromLTRB(16, 0, 16, 8),
                                    child: Wrap(spacing: 8, children: [
                                      if (canUpdate)
                                        TextButton(
                                            onPressed: () => update([row]),
                                            child: const Text(
                                                'Update within range')),
                                      if (row['latest'] is String &&
                                          row['latest'] != row['installed'])
                                        TextButton(
                                            onPressed: () async {
                                              await _open(
                                                  context,
                                                  _DetailsScreen(
                                                      api: widget.api,
                                                      name: name,
                                                      version: row['latest']
                                                          as String));
                                              if (mounted) await refresh();
                                            },
                                            child: Text(
                                                row['latestMajor'] == true
                                                    ? 'Review major upgrade'
                                                    : 'Review latest version')),
                                    ])),
                              ]));
                        }),
          ),
        ]),
      );
}

class _TreeScreen extends StatefulWidget {
  const _TreeScreen({required this.api, this.initial = ''});
  final PackageApi api;
  final String initial;
  @override
  State<_TreeScreen> createState() => _TreeState();
}

class _TreeState extends State<_TreeScreen> {
  final expanded = <int>{};
  List<PackageData>? nodes;
  Map<int?, List<PackageData>> children = {};
  List<String> problems = [];
  late String filter = widget.initial;
  String mode = 'All';
  String? error;
  bool truncated = false;

  @override
  void initState() {
    super.initState();
    refresh();
  }

  Future<void> refresh() async {
    try {
      final data = await widget.api.data('dependencyTree');
      final rows = _rows(data['nodes']);
      if (!mounted) return;
      setState(() {
        nodes = rows;
        children = {};
        for (final row in rows) {
          children.putIfAbsent(row['parent'] as int?, () => []).add(row);
        }
        expanded.clear();
        problems = _strings(data['problems']);
        truncated = data['truncated'] == true;
        error = null;
      });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  Future<void> why(String name) async {
    try {
      final rows = await widget.api.list('explain', {'name': name});
      if (!mounted) return;
      await showDialog<void>(
          context: context,
          builder: (context) => AlertDialog(
                title: Text('Why $name is installed'),
                scrollable: true,
                content: Text(rows.isEmpty
                    ? 'npm did not find an installed dependency by that name.'
                    : rows
                        .map((row) =>
                            '${row['location'] ?? row['name']} · ${row['version']}\n'
                            '${_rows(row['dependents']).map((dep) => '${dep['type']} ${dep['spec']} from ${dep['from'] ?? 'project root'}').join('\n')}')
                        .join('\n\n')),
                actions: [
                  TextButton(
                      onPressed: () => Navigator.pop(context),
                      child: const Text('Close'))
                ],
              ));
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  List<PackageData> visibleNodes() {
    if (filter.isNotEmpty || mode == 'Transitive') {
      return (nodes ?? [])
          .where((row) =>
              '${row['name']}'.contains(filter.toLowerCase()) &&
              (mode != 'Direct' || row['parent'] == null) &&
              (mode != 'Transitive' || row['parent'] != null))
          .toList();
    }
    final visible = <PackageData>[];
    final pending = [...?children[null]?.reversed];
    while (pending.isNotEmpty) {
      final row = pending.removeLast();
      visible.add(row);
      if (mode != 'Direct' && expanded.contains(row['id']))
        pending.addAll(children[row['id']]?.reversed ?? []);
    }
    return visible;
  }

  @override
  Widget build(BuildContext context) {
    final visible = visibleNodes();
    return Scaffold(
      appBar: AppBar(title: const Text('Dependency tree'), actions: [
        IconButton(
            onPressed: refresh,
            tooltip: 'Refresh dependency tree',
            icon: const Icon(Icons.refresh))
      ]),
      body: Column(children: [
        _field(context,
            label: 'Search dependency tree',
            initialValue: widget.initial,
            onChanged: (value) => setState(() => filter = value)),
        Wrap(
            spacing: 8,
            children: ['All', 'Direct', 'Transitive']
                .map((value) => ChoiceChip(
                    label: Text(value),
                    selected: mode == value,
                    onSelected: (_) => setState(() => mode = value)))
                .toList()),
        if (error != null) ErrorNotice(error!, retry: refresh),
        if (truncated)
          const Text('Showing a bounded portion of the dependency tree.'),
        if (problems.isNotEmpty)
          TextButton(
              onPressed: () => showDialog<void>(
                  context: context,
                  builder: (context) => AlertDialog(
                          title: const Text('Dependency problems'),
                          scrollable: true,
                          content: SelectableText(problems.join('\n')),
                          actions: [
                            TextButton(
                                onPressed: () => Navigator.pop(context),
                                child: const Text('Close')),
                          ])),
              child: Text('${problems.length} npm problems')),
        Expanded(
          child: nodes == null && error == null
              ? _loading('Building dependency tree')
              : visible.isEmpty
                  ? const Center(child: Text('No matching dependency nodes.'))
                  : _PackageList(
                      length: visible.length,
                      item: (context, index) {
                        final node = visible[index];
                        final id = node['id'] as int;
                        final name = node['name'] as String;
                        final canExpand = (children[id]?.isNotEmpty ?? false) &&
                            filter.isEmpty &&
                            mode == 'All';
                        final depth = (node['depth'] as int).clamp(0, 5);
                        return Padding(
                          padding:
                              EdgeInsetsDirectional.only(start: 10.0 * depth),
                          child: ListTile(
                            leading: canExpand
                                ? IconButton(
                                    onPressed: () => setState(() {
                                      if (!expanded.remove(id))
                                        expanded.add(id);
                                    }),
                                    icon: Icon(expanded.contains(id)
                                        ? Icons.expand_more
                                        : Icons.chevron_right),
                                    tooltip: expanded.contains(id)
                                        ? 'Collapse $name'
                                        : 'Expand $name',
                                  )
                                : null,
                            title: Text(name),
                            subtitle: Text([
                              node['version'] as String? ??
                                  'Version unavailable',
                              readableState(node['status']),
                              if (node['deduplicated'] == true) 'Deduplicated',
                              if (node['cycle'] == true) 'Repeated ancestor',
                              ..._strings(node['warnings']),
                            ].join(' · ')),
                            trailing: IconButton(
                                onPressed: () => why(name),
                                icon: const Icon(Icons.info_outline),
                                tooltip: 'Explain $name'),
                            onTap: () => _open(context,
                                _DetailsScreen(api: widget.api, name: name)),
                          ),
                        );
                      }),
        ),
      ]),
    );
  }
}
