import 'package:flutter/services.dart';

import '../../platform.dart';

class ProjectFilesApi {
  const ProjectFilesApi(this.id);
  final String id;

  Future<dynamic> call(String method, [Map<String, dynamic> args = const {}]) =>
      NodeHost.call(method, {'projectId': id, ...args});

  Future<Map<String, dynamic>> map(String method,
          [Map<String, dynamic> args = const {}]) async =>
      NodeHost.map(await call(method, args));

  Future<List<Map<String, dynamic>>> rows(String method,
          [Map<String, dynamic> args = const {}]) async =>
      NodeHost.maps(await call(method, args));

  static String join(String directory, String name) =>
      directory.isEmpty ? name : '$directory/$name';

  static bool sensitive(String path) => path.split('/').any(
        (name) =>
            name == 'node_modules' ||
            name == '.npmrc' ||
            name == '.env' ||
            name.startsWith('.env.'),
      );

  static bool manifest(String path) => const {
        'package.json',
        'package-lock.json',
        'npm-shrinkwrap.json',
        '.npmrc',
      }.contains(path.split('/').last);

  static bool hasCode(Object error, String code) =>
      error is PlatformException && error.code == code;
}

class FileEntry {
  FileEntry(Map<String, dynamic> data)
      : name = data['name'] as String,
        path = data['relativePath'] as String,
        type = data['type'] as String,
        bytes = data['size'] as int?,
        modified = DateTime.tryParse('${data['modifiedAt']}'),
        editable = data['editable'] == true;

  final String name, path, type;
  final int? bytes;
  final DateTime? modified;
  final bool editable;

  bool get directory => type == 'directory';
}
