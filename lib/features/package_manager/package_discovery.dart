part of 'package_manager_screen.dart';

class _DiscoverScreen extends StatefulWidget {
  const _DiscoverScreen({required this.api});
  final PackageApi api;

  @override
  State<_DiscoverScreen> createState() => _DiscoverState();
}

class _DiscoverState extends State<_DiscoverScreen> {
  final text = TextEditingController();
  final scroll = ScrollController();
  Timer? debounce;
  int revision = 0;
  int? next;
  bool loading = false, initial = true;
  String? error;
  List<RegistryPackage> packages = [];
  List<String> recent = [], viewed = [];

  @override
  void initState() {
    super.initState();
    scroll.addListener(() {
      if (scroll.position.extentAfter < 200 &&
          next != null &&
          !loading &&
          error == null) {
        unawaited(fetch(next!, revision));
      }
    });
    loadRecent();
  }

  Future<void> loadRecent() async {
    try {
      final data = await widget.api.data('recent');
      if (mounted)
        setState(() {
          recent = _strings(data['searches']);
          viewed = _strings(data['viewed']);
        });
    } catch (_) {}
  }

  void changed(String value) {
    debounce?.cancel();
    unawaited(
        widget.api.call('search.cancel').then<void>((_) {}, onError: (_) {}));
    final serial = ++revision;
    setState(() {
      initial = value.trim().isEmpty;
      packages = [];
      next = null;
      error = null;
      loading = !initial;
    });
    if (!initial)
      debounce =
          Timer(const Duration(milliseconds: 350), () => fetch(0, serial));
  }

  Future<void> fetch(int offset, int serial) async {
    if (!mounted || revision != serial) return;
    setState(() {
      loading = true;
      error = null;
    });
    try {
      final result = await widget.api.search(text.text.trim(), offset);
      if (mounted && revision == serial)
        setState(() {
          packages = [...packages, ...result.packages];
          next = result.next;
          loading = false;
        });
    } catch (failure) {
      if (mounted && revision == serial)
        setState(() {
          loading = false;
          error = errorMessage(failure);
        });
    }
  }

  Future<void> details(String name) async {
    await _open(context, _DetailsScreen(api: widget.api, name: name));
    if (mounted) loadRecent();
  }

  @override
  void dispose() {
    debounce?.cancel();
    unawaited(
        widget.api.call('search.cancel').then<void>((_) {}, onError: (_) {}));
    text.dispose();
    scroll.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('Discover packages')),
        body: Column(children: [
          _field(context,
              label: 'Package name or keyword',
              controller: text,
              onChanged: changed),
          if (loading)
            const LinearProgressIndicator(semanticsLabel: 'Searching registry'),
          if (error != null)
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16),
              child:
                  ErrorNotice(error!, retry: () => fetch(next ?? 0, revision)),
            ),
          Expanded(
            child: initial
                ? PageList(children: [
                    if (recent.isEmpty && viewed.isEmpty)
                      const Text(
                          'Search the configured registry by package name or keyword.'),
                    if (recent.isNotEmpty)
                      const SectionTitle('Recent searches'),
                    Wrap(
                        spacing: 8,
                        runSpacing: 8,
                        children: recent
                            .map((term) => ActionChip(
                                  label: Text(term),
                                  onPressed: () {
                                    text.text = term;
                                    changed(term);
                                  },
                                ))
                            .toList()),
                    if (viewed.isNotEmpty)
                      const SectionTitle('Recently viewed'),
                    ...viewed.map((name) => ListTile(
                        title: Text(name), onTap: () => details(name))),
                  ])
                : packages.isEmpty && !loading && error == null
                    ? const Center(
                        child: Text('No packages match this search.'))
                    : _PackageList(
                        controller: scroll,
                        length: packages.length + (next == null ? 0 : 1),
                        item: (context, index) {
                          if (index == packages.length)
                            return TextButton(
                                onPressed: loading
                                    ? null
                                    : () => fetch(next!, revision),
                                child: const Text('Load more packages'));
                          final item = packages[index];
                          return ListTile(
                            title: Text(item.name),
                            subtitle: Text(
                                [
                                  [item.version, item.publisher]
                                      .whereType<String>()
                                      .join(' · '),
                                  if (item.description != null)
                                    item.description!,
                                  if (item.keywords.isNotEmpty)
                                    item.keywords.take(4).join(', '),
                                  if (item.weeklyDownloads != null)
                                    '${item.weeklyDownloads} weekly downloads',
                                ].where((line) => line.isNotEmpty).join('\n'),
                                maxLines: 5,
                                overflow: TextOverflow.ellipsis),
                            trailing: const Icon(Icons.chevron_right),
                            onTap: () => details(item.name),
                          );
                        }),
          ),
        ]),
      );
}

class _DetailsScreen extends StatefulWidget {
  const _DetailsScreen({required this.api, required this.name, this.version});
  final PackageApi api;
  final String name;
  final String? version;

  @override
  State<_DetailsScreen> createState() => _DetailsState();
}

class _DetailsState extends State<_DetailsScreen> {
  PackageData? data;
  String? error;

  @override
  void initState() {
    super.initState();
    refresh();
  }

  Future<void> refresh() async {
    try {
      final result = await widget.api.data('metadata', {
        'name': widget.name,
        if (widget.version != null) 'version': widget.version,
      });
      if (mounted)
        setState(() {
          data = result;
          error = null;
        });
    } catch (failure) {
      if (mounted) setState(() => error = errorMessage(failure));
    }
  }

  @override
  Widget build(BuildContext context) {
    final item = data;
    final declared = _rows(item?['declared']);
    final installed = item?['installed'] as String?;
    return Scaffold(
      appBar: AppBar(title: Text(widget.name)),
      body: item == null && error == null
          ? _loading('Loading package details')
          : PageList(children: [
              if (error != null) ErrorNotice(error!, retry: refresh),
              if (item != null) ...[
                Text('${widget.name}@${item['version']}',
                    style: Theme.of(context).textTheme.headlineSmall),
                if (item['description'] case final String description)
                  Padding(
                      padding: const EdgeInsets.symmetric(vertical: 12),
                      child: Text(description)),
                Wrap(spacing: 8, runSpacing: 8, children: [
                  FilledButton.icon(
                    onPressed: () async {
                      await _change(context, widget.api, 'install',
                          detail: item, initialVersion: widget.version);
                      if (mounted) await refresh();
                    },
                    icon: const Icon(Icons.download),
                    label: Text(installed != null
                        ? 'Install another version'
                        : 'Install package'),
                  ),
                  if (declared.isNotEmpty)
                    OutlinedButton(
                        onPressed: () async {
                          await _change(context, widget.api, 'uninstall',
                              selected: [PackageSelection(widget.name)],
                              summary: declared
                                  .map((row) => readableState(row['category']))
                                  .join(', '));
                          if (mounted) await refresh();
                        },
                        child: const Text('Uninstall')),
                  OutlinedButton(
                      onPressed: () => Clipboard.setData(ClipboardData(
                          text:
                              'npm install ${widget.name}@${item['version']}')),
                      child: const Text('Copy install command')),
                  if (installed != null)
                    TextButton(
                        onPressed: () => _open(context,
                            _TreeScreen(api: widget.api, initial: widget.name)),
                        child: const Text('View dependency tree')),
                ]),
                const SectionTitle('Versions and compatibility'),
                _fact('Latest published', item['latest']),
                _fact('Installed', installed),
                _fact('Lockfile', item['locked']),
                for (final row in declared)
                  _fact('Declared · ${readableState(row['category'])}',
                      row['range']),
                for (final tag in _map(item['tags']).entries)
                  _fact(tag.key, tag.value),
                _fact('Node.js', item['engine']),
                _fact('Operating systems', _strings(item['os']).join(', ')),
                _fact('CPU architectures', _strings(item['cpu']).join(', ')),
                for (final warning in _strings(item['warnings']))
                  ListTile(
                      leading: Icon(warning == 'METADATA_COMPATIBLE'
                          ? Icons.info_outline
                          : Icons.warning_amber),
                      title: Text(readableState(warning)),
                      subtitle: warning == 'METADATA_COMPATIBLE'
                          ? const Text(
                              'Metadata checks are advisory for Android ARM64.')
                          : null),
                if (item['deprecated'] case final String warning)
                  ErrorNotice(warning),
                const SectionTitle('Publication'),
                _fact('License', item['license']),
                _fact('Publisher', item['publisher']),
                _fact('Maintainers', _strings(item['maintainers']).join(', ')),
                _fact('Registry', item['registry']),
                _fact('Published', item['publishedAt']),
                if (item['bytes'] case final int bytes)
                  _fact('Unpacked size',
                      '${(bytes / 1024).toStringAsFixed(1)} KiB'),
                for (final (label, key) in [
                  ('Repository', 'repository'),
                  ('Homepage', 'homepage')
                ])
                  if (item[key] case final String link)
                    ListTile(
                        title: Text(label),
                        subtitle: Text(link),
                        trailing: const Icon(Icons.open_in_new),
                        onTap: () => _external(context, widget.api, link)),
                for (final (label, key) in [
                  ('Dependencies', 'dependencies'),
                  ('Peer dependencies', 'peerDependencies'),
                  ('Optional dependencies', 'optionalDependencies')
                ])
                  if (_map(item[key]).isNotEmpty)
                    ExpansionTile(
                        title: Text(label),
                        children: _map(item[key])
                            .entries
                            .map((entry) => ListTile(
                                title: Text(entry.key),
                                subtitle: Text('${entry.value}'),
                                onTap: () => _open(
                                    context,
                                    _DetailsScreen(
                                        api: widget.api, name: entry.key))))
                            .toList()),
                if (item['readme'] case final String readme) ...[
                  const SectionTitle('README'),
                  _Readme(readme),
                ],
              ],
            ]),
    );
  }
}

Widget _fact(String label, Object? value) => value == null || value == ''
    ? const SizedBox.shrink()
    : Padding(
        padding: const EdgeInsets.symmetric(vertical: 4),
        child: Text('$label · $value'),
      );

Future<void> _external(BuildContext context, PackageApi api, String url) async {
  if (!await confirmAction(context, 'Open external link', url, 'Open')) return;
  try {
    await api.call('openLink', {'url': url, 'confirmed': true});
  } catch (failure) {
    if (context.mounted)
      ScaffoldMessenger.of(context)
          .showSnackBar(SnackBar(content: Text(errorMessage(failure))));
  }
}

class _Readme extends StatelessWidget {
  const _Readme(this.source);
  final String source;

  @override
  Widget build(BuildContext context) {
    final styles = Theme.of(context).textTheme;
    final lines = source.split('\n').take(700);
    var code = false;
    final text = <InlineSpan>[];
    for (final line in lines) {
      if (line.trimLeft().startsWith('```')) {
        code = !code;
        continue;
      }
      final heading = code ? null : RegExp(r'^#{1,6}\s+(.*)').firstMatch(line);
      var display = heading?.group(1) ?? line;
      if (!code) {
        display = display.replaceAllMapped(
            RegExp(r'!?\[([^\]]*)\]\([^)]*\)'), (match) => match[1] ?? '');
        display = display.replaceFirst(RegExp(r'^\s*[-*+]\s+'), '• ');
      }
      text.add(TextSpan(
          text: '$display\n',
          style: heading != null
              ? styles.titleMedium
              : code
                  ? const TextStyle(fontFamily: 'monospace')
                  : null));
    }
    return SelectableText.rich(
        TextSpan(style: styles.bodyMedium, children: text));
  }
}
