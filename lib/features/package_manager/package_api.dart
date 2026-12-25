import '../../platform.dart';

typedef PackageData = Map<String, dynamic>;

enum DependencyCategory { production, development, optional, peer }

enum PackageSave { defaultRange, exact, caret, tilde }

enum PackageNetwork { online, preferCached, offline }

extension PackageNetworkLabel on PackageNetwork {
  String get wire => switch (this) {
        PackageNetwork.online => 'ONLINE',
        PackageNetwork.preferCached => 'PREFER_CACHED',
        PackageNetwork.offline => 'OFFLINE',
      };
  String get label => switch (this) {
        PackageNetwork.online => 'Online',
        PackageNetwork.preferCached => 'Prefer cache',
        PackageNetwork.offline => 'Offline',
      };
}

class PackageSelection {
  const PackageSelection(
    this.name, {
    this.version,
    this.category = DependencyCategory.production,
    this.save = PackageSave.defaultRange,
  });
  final String name;
  final String? version;
  final DependencyCategory category;
  final PackageSave save;

  PackageData toWire() => {
        'name': name,
        if (version != null) 'version': version,
        'dependencyType': category.name.toUpperCase(),
        'saveStrategy': save == PackageSave.defaultRange
            ? 'DEFAULT'
            : save.name.toUpperCase(),
      };
}

class RegistryPackage {
  RegistryPackage(PackageData data)
      : name = data['name'] as String,
        version = data['version'] as String?,
        description = data['description'] as String?,
        publisher = data['publisher'] as String?,
        weeklyDownloads = data['weeklyDownloads'] as int?,
        keywords =
            (data['keywords'] as List? ?? []).whereType<String>().toList();

  final String name;
  final String? version, description, publisher;
  final int? weeklyDownloads;
  final List<String> keywords;
}

class InstalledPackage {
  InstalledPackage(PackageData data)
      : name = data['name'] as String,
        category = data['category'] as String,
        installed = data['installed'] as String?,
        declared = data['requested'] as String?,
        locked = data['locked'] as String?,
        status = data['status'] as String,
        deprecated = data['deprecated'] as String?,
        direct = data['direct'] == true;

  final String name, category, status;
  final String? installed, declared, locked, deprecated;
  final bool direct;
}

class PackageJob {
  const PackageJob(this.data);
  final PackageData data;

  String get id => data['jobId'] as String;
  String get state => data['state'] as String;
  String get operation => data['operation'] as String;
  bool get active =>
      !const {'COMPLETED', 'FAILED', 'CANCELLED'}.contains(state);
}

class PackageApi {
  const PackageApi(this.projectId);
  final String projectId;

  Future<dynamic> call(String method, [PackageData args = const {}]) =>
      NodeHost.call('packages.$method', {'projectId': projectId, ...args});

  Future<PackageData> data(String method,
          [PackageData args = const {}]) async =>
      NodeHost.map(await call(method, args));

  Future<List<PackageData>> list(String method,
          [PackageData args = const {}]) async =>
      NodeHost.maps(await call(method, args));

  Future<({List<RegistryPackage> packages, int? next})> search(
      String query, int offset) async {
    final result = await data('search', {'query': query, 'offset': offset});
    return (
      packages:
          NodeHost.maps(result['items']).map(RegistryPackage.new).toList(),
      next: result['nextOffset'] as int?,
    );
  }

  Future<PackageJob> begin(
    String method, {
    List<PackageSelection> selection = const [],
    PackageNetwork network = PackageNetwork.online,
    bool stop = false,
    bool restart = false,
    bool scripts = false,
    bool acceptWarnings = false,
    PackageData extra = const {},
  }) async =>
      PackageJob(await data(method, {
        'packages': selection.map((item) => item.toWire()).toList(),
        'networkMode': network.wire,
        'stopRunningServer': stop,
        'restartAfterInstall': restart,
        'allowLifecycleScripts': scripts,
        'acceptCompatibilityWarnings': acceptWarnings,
        ...extra,
      }));

  Stream<PackageData> get events async* {
    final cursor = NodeHostEventCursor();
    await for (final event in NodeHost.events) {
      final resync = cursor.needsSnapshot(event);
      if (resync) {
        yield {'type': 'snapshot.required', 'projectId': projectId};
      } else if (event['projectId'] == projectId ||
          event['projectId'] == null &&
              event['type'] == 'package.registryChanged') {
        yield event;
      }
    }
  }
}
