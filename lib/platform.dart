import 'package:flutter/services.dart';

class NodeHost {
  static const _eventChannel = EventChannel('nodehost/events/v1');
  static final events = _eventChannel.receiveBroadcastStream().map(map);
  static const _channel = MethodChannel('nodehost/control/v1');
  static Future<dynamic> call(String method,
          [Map<String, dynamic> args = const {}]) =>
      _channel.invokeMethod<dynamic>(method, args);

  static Map<String, dynamic> map(dynamic data) =>
      Map<String, dynamic>.from(data as Map);

  static List<Map<String, dynamic>> maps(dynamic data) =>
      (data as List).map(map).toList();

  static Future<List<Map<String, dynamic>>> projects() async =>
      maps(await call('project.list'));
}
