import 'package:flutter/services.dart';

class NodeHost {
  static const _channel = MethodChannel('nodehost/control/v1');
  static Future<dynamic> call(String method,
      [Map<String, dynamic> args = const {}]) =>
      _channel.invokeMethod<dynamic>(method, args);

  static Map<String, dynamic> map(dynamic data) =>
      Map<String, dynamic>.from(data as Map);

  static Future<List<Map<String, dynamic>>> projects() async =>
      (await call('project.list') as List).map(map).toList();
}
