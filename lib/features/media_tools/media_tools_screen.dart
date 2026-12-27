import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../core/ui.dart';
import '../../platform.dart';

const _operations = {
  'probe': 'Inspect media',
  'convert': 'Convert or transcode',
  'remux': 'Remux without re-encoding',
  'trim': 'Trim with stream copy',
  'audio.extract': 'Extract audio',
  'subtitles.extract': 'Extract subtitles',
  'subtitles.convert': 'Convert subtitles',
  'thumbnail.generate': 'Generate a thumbnail',
  'thumbnail.sprite': 'Generate a sprite and WebVTT',
  'streaming.generate': 'Generate adaptive streaming',
};

class MediaToolsScreen extends StatelessWidget {
  const MediaToolsScreen({super.key});

  @override
  Widget build(BuildContext context) => const DefaultTabController(
        length: 4,
        child: _MediaTabs(),
      );
}

class _MediaTabs extends StatefulWidget {
  const _MediaTabs();

  @override
  State<_MediaTabs> createState() => _MediaTabsState();
}

class _MediaTabsState extends State<_MediaTabs> with WidgetsBindingObserver {
  final _events = NodeHostEventCursor();
  final _fields = <String, TextEditingController>{};
  StreamSubscription<Map<String, dynamic>>? _subscription;
  Timer? _debounce;
  bool _refreshing = false, _pendingRefresh = false, _busy = false;
  String? _error;
  String? _input, _project;
  String _operation = 'probe', _streamFormat = 'HLS_AND_DASH';
  String _segmentType = 'FMP4';
  String? _container, _videoCodec, _audioCodec;
  bool _includeSubtitles = false, _keepPartial = false, _sprite = false;
  bool _streamCopy = false;
  List<Map<String, dynamic>> _inputs = [],
      _jobs = [],
      _outputs = [],
      _projects = [];
  Map<String, dynamic> _runtime = {},
      _capabilities = {},
      _cache = {},
      _serving = {};
  Map<Object?, Map> _jobMetrics = {};
  String? _resourceWarning;

  Future<dynamic> _call(String method,
          [Map<String, dynamic> args = const {}]) =>
      NodeHost.call('media.$method', args);

  TextEditingController _field(String key, [String value = '']) =>
      _fields.putIfAbsent(key, () => TextEditingController(text: value));

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _subscription = NodeHost.events.listen((event) {
      final reconcile = _events.needsSnapshot(event);
      final type = event['type'].toString();
      if (type == 'media.resourceWarning' && mounted) {
        final payload = event['payload'] as Map?;
        final warning = switch (payload?['reason']) {
          'BATTERY_LOW' => 'Android reports low battery.',
          'THERMAL_SEVERE' => 'Android reports severe thermal conditions.',
          'LOW_STORAGE' => 'The media job reached its storage limit.',
          _ => null,
        };
        if (warning != null) setState(() => _resourceWarning = warning);
      }
      if (reconcile ||
          type.startsWith('media.') ||
          type.startsWith('streaming.')) {
        _debounce?.cancel();
        _debounce = Timer(const Duration(milliseconds: 200), _refresh);
      }
    }, onError: (Object _) => _refresh());
    unawaited(_refresh());
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) unawaited(_refresh());
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _debounce?.cancel();
    _subscription?.cancel();
    for (final controller in _fields.values) {
      controller.dispose();
    }
    super.dispose();
  }

  Future<void> _refresh() async {
    if (_refreshing) {
      _pendingRefresh = true;
      return;
    }
    _refreshing = true;
    try {
      final values = await Future.wait([
        _call('runtimeInfo'),
        _call('inputs.list'),
        _call('jobs.list'),
        _call('outputs.list'),
        _call('cache.info'),
        _call('serving.status'),
        NodeHost.projects(),
      ]);
      final jobs = NodeHost.maps(values[2]);
      final metrics = <Object?, Map>{};
      if (jobs.any((job) => job['endedAt'] == null)) {
        try {
          await NodeHost.call('monitoring.visible', {'visible': true});
          final snapshot =
              NodeHost.map(await NodeHost.call('monitoring.snapshot'));
          for (final process
              in (snapshot['processes'] as List? ?? []).whereType<Map>()) {
            final generation = process['processGeneration'];
            final samples = process['metrics'];
            if (generation != null && samples is Map)
              metrics[generation] = samples;
          }
        } on PlatformException {
          // Job state is still available when process monitoring cannot collect a sample.
        }
      }
      if (!mounted) return;
      setState(() {
        _runtime = NodeHost.map(values[0]);
        _inputs = NodeHost.maps(values[1]);
        _jobs = jobs;
        _jobMetrics = metrics;
        _outputs = NodeHost.maps(values[3]);
        _cache = NodeHost.map(values[4]);
        _serving = NodeHost.map(values[5]);
        _projects = NodeHost.maps(values[6]);
        if (!_inputs.any((item) => item['id'] == _input)) {
          _input = _inputs.firstOrNull?['id'] as String?;
        }
        if (!_projects.any((item) => item['id'] == _project)) _project = null;
      });
    } catch (error) {
      if (mounted) setState(() => _error = errorMessage(error));
    } finally {
      _refreshing = false;
      if (_pendingRefresh && mounted) {
        _pendingRefresh = false;
        unawaited(_refresh());
      }
    }
  }

  Future<void> _action(Future<void> Function() work) async {
    if (_busy) return;
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      await work();
    } catch (error) {
      if (mounted) setState(() => _error = errorMessage(error));
    } finally {
      if (mounted) {
        setState(() => _busy = false);
        unawaited(_refresh());
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Scaffold(
      appBar: AppBar(
        title: const Text('Media Tools'),
        actions: [
          IconButton(
            tooltip: 'Refresh media tools',
            onPressed: _busy ? null : _refresh,
            icon: const Icon(Icons.refresh),
          ),
        ],
        bottom: const TabBar(
          isScrollable: true,
          tabAlignment: TabAlignment.start,
          tabs: [
            Tab(text: 'Process'),
            Tab(text: 'Jobs and outputs'),
            Tab(text: 'Runtime'),
            Tab(text: 'Storage'),
          ],
        ),
      ),
      body: Column(
        children: [
          if (_busy)
            const LinearProgressIndicator(
                semanticsLabel: 'Media request in progress'),
          if (_resourceWarning case final warning?)
            ListTile(
              title: Semantics(liveRegion: true, child: Text(warning)),
              trailing: IconButton(
                tooltip: 'Dismiss resource warning',
                icon: const Icon(Icons.close),
                onPressed: () => setState(() => _resourceWarning = null),
              ),
            ),
          if (_error case final error?)
            Material(
              color: theme.colorScheme.errorContainer,
              child: ListTile(
                title: Semantics(
                  liveRegion: true,
                  child: Text(error,
                      style:
                          TextStyle(color: theme.colorScheme.onErrorContainer)),
                ),
                trailing: IconButton(
                  tooltip: 'Dismiss message',
                  onPressed: () => setState(() => _error = null),
                  icon: const Icon(Icons.close),
                ),
              ),
            ),
          Expanded(
            child: TabBarView(children: [
              _page('process', _process(context)),
              _page('jobs', _jobList(context)),
              _page('runtime', _runtimePanel(context)),
              _page('storage', _storage(context)),
            ]),
          ),
        ],
      ),
    );
  }

  Widget _page(String name, List<Widget> children) => ListView(
        key: PageStorageKey(name),
        padding: const EdgeInsets.fromLTRB(20, 20, 20, 32),
        children: [
          Align(
            alignment: Alignment.topCenter,
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 860),
              child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: children),
            ),
          ),
        ],
      );

  Widget _heading(BuildContext context, String title) => Padding(
        padding: const EdgeInsets.only(top: 12, bottom: 10),
        child: Semantics(
            header: true,
            child: Text(title, style: Theme.of(context).textTheme.titleLarge)),
      );

  Widget _gap() => const SizedBox(height: 12);

  Widget _choice(String label, String? value, Map<String, String> items,
          ValueChanged<String?> change) =>
      DropdownButtonFormField<String>(
        key: ValueKey((label, value)),
        initialValue: items.containsKey(value) ? value : null,
        isExpanded: true,
        decoration: InputDecoration(
            labelText: label, border: const OutlineInputBorder()),
        items: items.entries
            .map((item) => DropdownMenuItem(
                  value: item.key,
                  child: Text(item.value, overflow: TextOverflow.ellipsis),
                ))
            .toList(),
        onChanged: _busy ? null : change,
      );

  Widget _entry(String key, String label,
          {String initial = '',
          String? hint,
          bool numeric = false,
          int lines = 1}) =>
      Padding(
        padding: const EdgeInsets.only(bottom: 12),
        child: TextField(
          controller: _field(key, initial),
          decoration: InputDecoration(
              labelText: label,
              hintText: hint,
              border: const OutlineInputBorder()),
          keyboardType: numeric
              ? const TextInputType.numberWithOptions(decimal: true)
              : TextInputType.text,
          maxLines: lines,
        ),
      );

  List<Widget> _process(BuildContext context) => [
        _heading(context, 'Media input'),
        Wrap(spacing: 10, runSpacing: 8, children: [
          FilledButton.tonalIcon(
            onPressed: _busy
                ? null
                : () => _action(() async {
                      final picked = await _call('inputs.pick');
                      if (mounted && picked is List && picked.isNotEmpty) {
                        setState(() {
                          _project = null;
                          _input = NodeHost.map(picked.first)['id'] as String;
                        });
                      }
                    }),
            icon: const Icon(Icons.upload_file),
            label: const Text('Import media'),
          ),
          if (_project != null)
            TextButton(
                onPressed: () => setState(() => _project = null),
                child: const Text('Use imported media')),
        ]),
        _gap(),
        if (_project == null && _inputs.isNotEmpty)
          _choice(
              'Imported media',
              _input,
              {
                for (final input in _inputs)
                  input['id'] as String: input['name'] as String
              },
              (value) => setState(() => _input = value)),
        if (_projects.isNotEmpty) ...[
          _gap(),
          _choice(
              'Or use a project file',
              _project,
              {
                for (final project in _projects)
                  project['id'] as String:
                      project['name']?.toString() ?? 'Project',
              },
              (value) => setState(() => _project = value)),
        ],
        if (_project != null) ...[
          _gap(),
          _entry('path', 'Path relative to project source')
        ],
        _heading(context, 'Operation'),
        _choice(
            'Media operation',
            _operation,
            _operations,
            (value) => setState(() {
                  _operation = value!;
                  _container = _videoCodec = _audioCodec = null;
                  _fields['filename']?.clear();
                })),
        _gap(),
        if (_operation == 'streaming.generate')
          ..._streamingFields()
        else if (_operation.startsWith('thumbnail.')) ...[
          _entry('thumbHeight', 'Thumbnail height', numeric: true),
          if (_operation == 'thumbnail.sprite')
            _entry('interval', 'Thumbnail interval in seconds',
                initial: '5', numeric: true)
          else
            _entry('at', 'Timestamp in seconds', initial: '0', numeric: true),
        ] else if (_operation != 'probe')
          ..._conversionFields(),
        if (_operation != 'probe')
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            title:
                const Text('Keep incomplete files on failure or cancellation'),
            value: _keepPartial,
            onChanged: (value) => setState(() => _keepPartial = value),
          ),
        if (_runtime['available'] != true && _runtime.isNotEmpty)
          const Text(
              'The Android media runtime is unavailable. Check Runtime for details.'),
        _gap(),
        Align(
          alignment: Alignment.centerLeft,
          child: FilledButton.icon(
            onPressed: _busy ||
                    _runtime['available'] != true ||
                    (_input == null && _project == null)
                ? null
                : () => _action(() async {
                      final tabs = DefaultTabController.of(context);
                      await _call(_operation, _request());
                      if (mounted) tabs.animateTo(1);
                    }),
            icon: const Icon(Icons.play_arrow),
            label: Text(
                _operation == 'probe' ? 'Inspect media' : 'Start media job'),
          ),
        ),
      ];

  List<Widget> _conversionFields() {
    final subtitles = _operation.startsWith('subtitles.');
    final audio = _operation == 'audio.extract';
    final copy = _operation == 'trim' || _operation == 'remux';
    final choices = subtitles
        ? {'vtt': 'WebVTT', 'srt': 'SubRip', 'ass': 'ASS'}
        : audio
            ? {
                'aac': 'AAC',
                'flac': 'FLAC',
                'wav': 'WAV',
                'mp3': 'MP3 (copy)',
                'ac3': 'AC-3',
                'eac3': 'E-AC-3'
              }
            : {
                'mp4': 'MP4',
                'mkv': 'Matroska',
                'mov': 'MOV',
                'webm': 'WebM',
                'ts': 'MPEG-TS',
                'avi': 'AVI'
              };
    final encoders = ((_capabilities['encoders'] as List?) ?? const [])
        .cast<String>()
        .toSet();
    final video = {
      'copy': 'Copy stream',
      if (encoders.contains('libopenh264')) 'libopenh264': 'H.264 (OpenH264)',
      if (encoders.contains('mpeg4')) 'mpeg4': 'MPEG-4 Part 2',
    };
    final codecs = {
      'copy': 'Copy stream',
      for (final codec in const ['aac', 'flac', 'pcm_s16le', 'ac3', 'eac3'])
        if (encoders.contains(codec)) codec: codec.toUpperCase(),
    };
    return [
      _choice('Output format', _container ?? choices.keys.first, choices,
          (value) => setState(() => _container = value)),
      _gap(),
      if (!copy && !subtitles) ...[
        if (!audio) ...[
          _choice('Video encoder', _videoCodec, video,
              (value) => setState(() => _videoCodec = value)),
          _gap(),
        ],
        _choice('Audio encoder', _audioCodec, codecs,
            (value) => setState(() => _audioCodec = value)),
        _gap(),
        if (_capabilities.isEmpty)
          Align(
            alignment: Alignment.centerLeft,
            child: TextButton(
                onPressed: _busy ? null : _loadCapabilities,
                child: const Text('Load available encoders')),
          ),
      ],
      if (!copy && !audio && !subtitles) ...[
        _entry('height', 'Output height', numeric: true),
        _entry('videoBitrate', 'Video bitrate in kbps', numeric: true),
        _entry('frameRate', 'Frames per second', numeric: true),
      ],
      if (!copy && !subtitles) ...[
        _entry('audioBitrate', 'Audio bitrate in kbps', numeric: true),
        _entry('audioChannels', 'Audio channel count', numeric: true),
      ],
      if (!subtitles)
        _entry('audioTracks', 'Audio stream indices', hint: 'For example, 1,2'),
      if (subtitles)
        _entry('subtitleTracks', 'Subtitle stream index', numeric: true),
      if (_operation == 'trim') ...[
        _entry('start', 'Start in seconds', initial: '0', numeric: true),
        _entry('end', 'End in seconds', numeric: true),
      ],
      _entry('filename', 'Output filename'),
    ];
  }

  List<Widget> _streamingFields() => [
        _choice(
            'Manifest format',
            _streamFormat,
            const {
              'HLS_AND_DASH': 'HLS and MPEG-DASH',
              'HLS': 'HLS',
              'DASH': 'MPEG-DASH'
            },
            (value) => setState(() {
                  _streamFormat = value!;
                  _segmentType = 'FMP4';
                  _includeSubtitles = false;
                })),
        _gap(),
        _choice(
            'Segment format',
            _segmentType,
            {
              'FMP4': 'Fragmented MP4',
              if (_streamFormat != 'DASH') 'MPEG_TS': 'MPEG-TS for HLS',
              if (_streamFormat == 'DASH') 'WEBM': 'WebM stream copy',
            },
            (value) => setState(() {
                  _segmentType = value!;
                  if (value == 'WEBM') _streamCopy = true;
                })),
        _gap(),
        _entry('segment', 'Segment duration in seconds',
            initial: '4', numeric: true),
        SwitchListTile(
          contentPadding: EdgeInsets.zero,
          title: const Text('Copy compatible encoded streams'),
          value: _streamCopy,
          onChanged: _segmentType == 'WEBM'
              ? null
              : (value) => setState(() => _streamCopy = value),
        ),
        if (!_streamCopy)
          _entry('ladder', 'Video heights and bitrates',
              hint: 'One per line, for example 360:800', lines: 3),
        _entry('audioTracks', 'Audio stream indices', hint: 'For example, 1,2'),
        if (_streamFormat == 'HLS') ...[
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            title: const Text('Include text subtitle renditions'),
            value: _includeSubtitles,
            onChanged: (value) => setState(() => _includeSubtitles = value),
          ),
          if (_includeSubtitles)
            _entry('subtitleTracks', 'Subtitle stream indices',
                hint: 'For example, 3,4'),
        ],
        SwitchListTile(
          contentPadding: EdgeInsets.zero,
          title: const Text('Generate WebVTT sprite thumbnails'),
          value: _sprite,
          onChanged: (value) => setState(() => _sprite = value),
        ),
      ];

  String _value(String key) => _fields[key]?.text.trim() ?? '';

  Map<String, dynamic> _request() {
    final streaming = _operation == 'streaming.generate';
    final thumbnails = _operation.startsWith('thumbnail.');
    final subtitles = _operation.startsWith('subtitles.');
    final copy = _operation == 'trim' || _operation == 'remux';
    final result = <String, dynamic>{
      if (_project != null) ...{
        'projectId': _project,
        'path': _value('path')
      } else
        'inputId': _input,
      if (_operation != 'probe') 'keepPartial': _keepPartial,
    };
    void field(String input, String api, Object Function(String) parse) {
      final value = _value(input);
      if (value.isEmpty) return;
      try {
        result[api] = parse(value);
      } on FormatException {
        throw FormatException('Check the value entered for $api.');
      }
    }

    List<int> indices(String value) =>
        value.split(',').map((entry) => int.parse(entry.trim())).toList();
    if (streaming) {
      result.addAll({
        'format': _streamFormat,
        'container': _segmentType,
        'includeSubtitles': _includeSubtitles,
        'generateThumbnails': _sprite,
        'streamCopy': _streamCopy,
      });
      field('segment', 'segmentDurationSeconds', int.parse);
      field('audioTracks', 'audioTracks', indices);
      if (_includeSubtitles) field('subtitleTracks', 'subtitleTracks', indices);
      if (!_streamCopy) {
        field(
            'ladder',
            'videoRepresentations',
            (value) => value
                    .split('\n')
                    .where((line) => line.trim().isNotEmpty)
                    .map((line) {
                  final parts = line.split(':');
                  if (parts.length != 2) throw const FormatException();
                  return {
                    'height': int.parse(parts[0].trim()),
                    'bitrateKbps': int.parse(parts[1].trim())
                  };
                }).toList());
      }
    } else if (thumbnails) {
      field('thumbHeight', 'height', int.parse);
      if (_operation == 'thumbnail.sprite') {
        field('interval', 'intervalSeconds', int.parse);
      } else {
        field('at', 'atSeconds', double.parse);
      }
    } else if (_operation != 'probe') {
      if (_container != null) result['container'] = _container;
      if (_videoCodec != null) result['videoCodec'] = _videoCodec;
      if (_audioCodec != null) result['audioCodec'] = _audioCodec;
      if (!copy && !subtitles) {
        field('audioBitrate', 'audioBitrateKbps', int.parse);
        field('audioChannels', 'audioChannels', int.parse);
      }
      if (_operation == 'convert') {
        field('height', 'height', int.parse);
        field('videoBitrate', 'videoBitrateKbps', int.parse);
        field('frameRate', 'frameRate', int.parse);
      }
      if (subtitles) {
        field('subtitleTracks', 'subtitleTracks', indices);
      } else {
        field('audioTracks', 'audioTracks', indices);
      }
      if (_operation == 'trim') {
        field('start', 'startSeconds', double.parse);
        field('end', 'endSeconds', double.parse);
      }
      field('filename', 'filename', (value) => value);
    }
    return result;
  }

  List<Widget> _jobList(BuildContext context) {
    final active = _jobs.where((job) => job['endedAt'] == null);
    final history =
        _jobs.where((job) => job['endedAt'] != null && job['output'] == null);
    return [
      if (_serving['active'] == true) _serverPanel(context),
      _heading(context, 'Active jobs'),
      if (active.isEmpty) const Text('No media jobs are running.'),
      for (final job in active) _job(context, job),
      _heading(context, 'Completed outputs'),
      if (_outputs.isEmpty) const Text('Completed outputs appear here.'),
      for (final job in _outputs) _job(context, job),
      if (history.isNotEmpty) ...[
        _heading(context, 'History'),
        for (final job in history) _job(context, job),
      ],
    ];
  }

  Widget _job(BuildContext context, Map<String, dynamic> job) {
    final id = job['jobId'] as String;
    final operation = job['operation'] as String;
    final status = readableState(job['state'].toString());
    final running = job['endedAt'] == null;
    final completed = job['output'] != null;
    final progress = job['progress'] as Map?;
    final fraction = (progress?['fraction'] as num?)?.toDouble();
    final speed = progress?['speed'] as num?;
    final samples = _jobMetrics[job['generation']];
    final cpu = (samples?['cpuPercent'] as Map?)?['value'] as num?;
    final rss = (samples?['memoryRssBytes'] as Map?)?['value'];
    return ExpansionTile(
      key: PageStorageKey(id),
      leading: Icon(running
          ? Icons.hourglass_top
          : completed
              ? Icons.check_circle_outline
              : Icons.history),
      title: Text(_operations[operation] ?? operation),
      subtitle: Text([
        status,
        if (speed != null) '${speed.toStringAsFixed(2)}×',
        if (job['message'] != null) job['message']
      ].join(' · ')),
      childrenPadding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
      expandedCrossAxisAlignment: CrossAxisAlignment.start,
      children: [
        if (running) ...[
          LinearProgressIndicator(
              semanticsLabel: 'Encoding progress', value: fraction),
          if (fraction != null) Text('${(fraction * 100).round()}%'),
          if (job['pid'] != null) Text('Process ${job['pid']}'),
          if (cpu != null) Text('CPU ${cpu.toStringAsFixed(1)}% of one core'),
          if (rss is num) Text('Resident memory ${_bytes(rss)}'),
        ],
        if (job['errorCode'] != null)
          SelectableText(job['errorCode'].toString()),
        Wrap(spacing: 8, runSpacing: 6, children: [
          if (running)
            TextButton(
                onPressed: _busy
                    ? null
                    : () => _action(() async {
                          await _call('jobs.cancel', {'jobId': id});
                        }),
                child: const Text('Cancel job')),
          if (!running && !completed)
            TextButton(
                onPressed: _busy
                    ? null
                    : () => _action(() async {
                          await _call('jobs.retry', {'jobId': id});
                        }),
                child: const Text('Retry')),
          if (job['partialAvailable'] == true)
            TextButton(
                onPressed: _busy
                    ? null
                    : () => _remove(context, 'cache.remove',
                        'Discard incomplete files?', {'jobId': id}),
                child: const Text('Discard incomplete files')),
          if (completed) ...[
            TextButton(
                onPressed: _busy
                    ? null
                    : () => _action(() async {
                          await _call('outputs.export', {'jobId': id});
                        }),
                child: Text(
                    operation == 'probe' ? 'Export JSON' : 'Export output')),
            if (operation == 'probe')
              TextButton(
                  onPressed: _busy
                      ? null
                      : () => _details(
                          'Media metadata', 'probe.result', {'jobId': id}),
                  child: const Text('View metadata')),
            if (operation == 'streaming.generate')
              for (final format
                  in (job['formats'] as List? ?? const []).cast<String>()) ...[
                TextButton(
                    onPressed: _busy
                        ? null
                        : () => _details('$format manifest',
                            '${format.toLowerCase()}.inspect', {'jobId': id}),
                    child: Text('Inspect $format')),
                TextButton(
                    onPressed: _busy ? null : () => _serve(context, id, format),
                    child: Text('Serve $format')),
              ]
            else if (operation != 'probe')
              TextButton(
                  onPressed: _busy ? null : () => _serve(context, id, null),
                  child: const Text('Serve output')),
            TextButton(
                onPressed: _busy
                    ? null
                    : () => _remove(context, 'outputs.remove',
                        'Remove this output?', {'jobId': id}),
                child: const Text('Remove output')),
          ],
        ]),
      ],
    );
  }

  Future<void> _details(
          String title, String method, Map<String, dynamic> args) =>
      _action(() async {
        final result = await _call(method, args);
        if (mounted) await _showDetails(title, result);
      });

  Future<void> _showDetails(String title, Object? result) =>
      Navigator.of(context).push(MaterialPageRoute<void>(
        builder: (_) => Scaffold(
          appBar: AppBar(title: Text(title)),
          body: ListView(padding: const EdgeInsets.all(20), children: [
            SelectableText(const JsonEncoder.withIndent('  ').convert(result)),
          ]),
        ),
      ));

  Future<void> _serve(BuildContext context, String id, String? format) async {
    final lan = await showDialog<bool>(
      context: context,
      builder: (context) => SimpleDialog(
          title: const Text('Where should the output be available?'),
          children: [
            SimpleDialogOption(
                onPressed: () => Navigator.pop(context, false),
                child: const Text('This device only')),
            SimpleDialogOption(
                onPressed: () => Navigator.pop(context, true),
                child: const Text('Devices on my local network')),
          ]),
    );
    if (lan == null || !mounted) return;
    await _action(() async {
      final value = await _call('serving.start', {
        'jobId': id,
        if (format != null) 'format': format,
        'lan': lan,
        'confirmed': lan,
      });
      if (mounted) setState(() => _serving = NodeHost.map(value));
    });
  }

  Widget _serverPanel(BuildContext context) => Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          _heading(
              context,
              _serving['lan'] == true
                  ? 'Serving on the local network'
                  : 'Serving on this device'),
          for (final url in [
            _serving['url'],
            ...(_serving['lanUrls'] as List? ?? [])
          ])
            if (url is String)
              ListTile(
                contentPadding: EdgeInsets.zero,
                title: SelectableText(url),
                trailing: IconButton(
                    tooltip: 'Copy media URL',
                    icon: const Icon(Icons.copy),
                    onPressed: () =>
                        Clipboard.setData(ClipboardData(text: url))),
              ),
          Wrap(spacing: 8, children: [
            TextButton(
                onPressed: _busy
                    ? null
                    : () => _action(() async {
                          await _call('serving.open');
                        }),
                child: const Text('Open in player')),
            TextButton(
                onPressed: _busy
                    ? null
                    : () => _action(() async {
                          await _call('serving.stop');
                        }),
                child: const Text('Stop serving')),
          ]),
        ],
      );

  Future<void> _loadCapabilities() => _action(() async {
        final data = NodeHost.map(await _call('capabilities'));
        if (mounted) setState(() => _capabilities = data);
      });

  List<Widget> _runtimePanel(BuildContext context) {
    final build = _runtime['build'] as Map?;
    final version = (build?['ffmpeg'] as Map?)?['version'];
    return [
      _heading(context, 'Android media runtime'),
      Text(_runtime['available'] == true
          ? 'FFmpeg and FFprobe $version · ${build?['abi']}'
          : _runtime.isEmpty
              ? 'Checking packaged executables…'
              : 'Packaged media tools are unavailable.'),
      Text(
          'Integrity ${_runtime['integrity']?.toString().toLowerCase() ?? 'pending'}'),
      _gap(),
      Wrap(spacing: 8, runSpacing: 8, children: [
        FilledButton.tonal(
            onPressed: _busy || _runtime['available'] != true
                ? null
                : _loadCapabilities,
            child: const Text('Read runtime capabilities')),
        OutlinedButton(
            onPressed: _busy
                ? null
                : () =>
                    _details('Runtime integrity', 'runtime.verify', const {}),
            child: const Text('Verify integrity')),
      ]),
      if (_capabilities.isNotEmpty)
        for (final entry in const {
          'encoders': 'Encoders',
          'decoders': 'Decoders',
          'formats': 'Containers',
          'streamingMuxers': 'Streaming muxers',
          'filters': 'Filters',
          'protocols': 'Protocols',
          'hardwareAccelerationIndicators': 'Hardware acceleration indicators',
        }.entries)
          ExpansionTile(
            title: Text(entry.value),
            childrenPadding: const EdgeInsets.all(16),
            expandedCrossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if ((_capabilities[entry.key] as List?)?.isNotEmpty == true)
                for (final value in _capabilities[entry.key] as List)
                  Text(value is Map
                      ? '${value['name']}${value['demux'] == true ? ' · read' : ''}${value['mux'] == true ? ' · write' : ''}'
                      : value.toString())
              else
                const Text('None reported by the runtime.'),
            ],
          ),
      _heading(context, 'Stremio compatibility'),
      const Text(
          'No verified loopback-only profile is available for the official desktop server.'),
      Align(
        alignment: Alignment.centerLeft,
        child: TextButton(
          onPressed: _busy
              ? null
              : () => _action(() async {
                    final report =
                        await NodeHost.call('compatibility.stremio.inspect');
                    if (!mounted) return;
                    await _showDetails('Stremio compatibility', report);
                  }),
          child: const Text('View compatibility report'),
        ),
      ),
    ];
  }

  List<Widget> _storage(BuildContext context) => [
        _heading(context, 'Media storage'),
        for (final entry in const {
          'inputsBytes': 'Imported media',
          'outputsBytes': 'Generated outputs',
          'temporaryBytes': 'Temporary and incomplete files',
          'usableDeviceBytes': 'Free device space',
        }.entries)
          ListTile(
            contentPadding: EdgeInsets.zero,
            title: Text(entry.value),
            subtitle: Text(_bytes(_cache[entry.key])),
          ),
        Align(
          alignment: Alignment.centerLeft,
          child: OutlinedButton(
            onPressed: _busy
                ? null
                : () => _remove(context, 'cache.clear',
                    'Clear temporary media files?', const {}),
            child: const Text('Clear temporary files'),
          ),
        ),
        Align(
          alignment: Alignment.centerLeft,
          child: TextButton(
            onPressed: _busy ? null : _editLimits,
            child: const Text('Media job limits'),
          ),
        ),
        _heading(context, 'Imported files'),
        for (final file in _inputs)
          ListTile(
            contentPadding: EdgeInsets.zero,
            title: Text(file['name'].toString()),
            subtitle: Text(_bytes(file['bytes'])),
            trailing: IconButton(
              tooltip: 'Remove imported media',
              icon: const Icon(Icons.delete_outline),
              onPressed: _busy
                  ? null
                  : () => _remove(context, 'inputs.remove',
                      'Remove this imported file?', {'inputId': file['id']}),
            ),
          ),
        if (_inputs.isEmpty)
          const Text('Use Import media on the Process tab to add a file.'),
      ];

  Future<void> _editLimits() => _action(() async {
        final settings = NodeHost.map(await _call('settings.get'));
        if (!mounted) return;
        final fields = {
          'concurrency': 'Concurrent jobs (1–2)',
          'threads': 'Threads per encoder (1–8)',
          'storageMiB': 'Media storage limit in MiB',
          'timeoutSeconds': 'Job timeout in seconds',
        };
        final form = GlobalKey<FormState>();
        final limits = <String, dynamic>{};
        var stop = settings['stopOnSevereThermal'] == true;
        final save = await showDialog<bool>(
          context: context,
          builder: (context) => StatefulBuilder(
            builder: (context, setDialogState) => AlertDialog(
              title: const Text('Media job limits'),
              content: SingleChildScrollView(
                child: Form(
                  key: form,
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      for (final field in fields.entries)
                        TextFormField(
                          initialValue: settings[field.key].toString(),
                          decoration: InputDecoration(labelText: field.value),
                          keyboardType: TextInputType.number,
                          validator: (value) =>
                              int.tryParse(value ?? '') == null
                                  ? 'Enter a whole number'
                                  : null,
                          onSaved: (value) =>
                              limits[field.key] = int.parse(value!),
                        ),
                      SwitchListTile(
                        title: const Text(
                            'Stop media jobs during severe thermal conditions'),
                        contentPadding: EdgeInsets.zero,
                        value: stop,
                        onChanged: (value) =>
                            setDialogState(() => stop = value),
                      ),
                    ],
                  ),
                ),
              ),
              actions: [
                TextButton(
                    onPressed: () => Navigator.pop(context),
                    child: const Text('Cancel')),
                FilledButton(
                  onPressed: () {
                    if (form.currentState?.validate() != true) return;
                    form.currentState!.save();
                    Navigator.pop(context, true);
                  },
                  child: const Text('Save limits'),
                ),
              ],
            ),
          ),
        );
        if (save == true)
          await _call(
              'settings.update', {...limits, 'stopOnSevereThermal': stop});
      });

  Future<void> _remove(BuildContext context, String method, String title,
      Map<String, dynamic> args) async {
    if (!await confirmAction(
        context,
        title,
        'This removes the selected files from NodeHost media storage.',
        'Remove')) return;
    if (!mounted) return;
    await _action(() async {
      await _call(method, {...args, 'confirmed': true});
    });
  }

  static String _bytes(Object? value) => value is num
      ? '${(value / (1024 * 1024)).toStringAsFixed(1)} MiB'
      : 'Unavailable';
}
