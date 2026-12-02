import 'dart:convert';

import 'package:flutter/services.dart';

class HubEvent {
  const HubEvent({
    required this.type,
    required this.pid,
    required this.moduleId,
    required this.ts,
    this.level,
    this.msg,
    this.state,
    this.detail,
  });

  factory HubEvent.fromMap(Map<dynamic, dynamic> map) {
    return HubEvent(
      type: map['type'] as String? ?? '',
      pid: (map['pid'] as num?)?.toInt() ?? 0,
      moduleId: map['moduleId'] as String? ?? '',
      ts: (map['ts'] as num?)?.toInt() ?? 0,
      level: map['level'] as String?,
      msg: map['msg'] as String?,
      state: map['state'] as String?,
      detail: map['detail'] as String?,
    );
  }

  final String type;
  final int pid;
  final String moduleId;
  final int ts;
  final String? level;
  final String? msg;
  final String? state;
  final String? detail;
}

class HubProcessInfo {
  const HubProcessInfo({
    required this.pid,
    required this.moduleId,
    required this.kind,
    required this.state,
    required this.startedAt,
    required this.uptimeMs,
    required this.permissions,
  });

  factory HubProcessInfo.fromMap(Map<dynamic, dynamic> map) {
    return HubProcessInfo(
      pid: (map['pid'] as num?)?.toInt() ?? 0,
      moduleId: map['moduleId'] as String? ?? '',
      kind: map['kind'] as String? ?? '',
      state: map['state'] as String? ?? '',
      startedAt: (map['startedAt'] as num?)?.toInt() ?? 0,
      uptimeMs: (map['uptimeMs'] as num?)?.toInt() ?? 0,
      permissions: (map['permissions'] as List<dynamic>? ?? const [])
          .whereType<String>()
          .toList(growable: false),
    );
  }

  final int pid;
  final String moduleId;
  final String kind;
  final String state;
  final int startedAt;
  final int uptimeMs;
  final List<String> permissions;
}

class HubChannel {
  HubChannel._();

  static final HubChannel instance = HubChannel._();

  static const _methodChannel = MethodChannel('com.modularhub.app/core');
  static const _eventChannel = EventChannel('com.modularhub.app/events');

  Stream<HubEvent> get events {
    return _eventChannel
        .receiveBroadcastStream()
        .map((event) => HubEvent.fromMap(event as Map<dynamic, dynamic>));
  }

  Future<int> startScript(String moduleId, [Map<String, dynamic> args = const {}]) async {
    final pid = await _methodChannel.invokeMethod<int>('startScript', {
      'moduleId': moduleId,
      'argsJson': jsonEncode(args),
    });
    if (pid == null) {
      throw StateError('El core no devolvió pid para $moduleId');
    }
    return pid;
  }

  Future<bool> stopScript(int pid) async {
    final stopped = await _methodChannel.invokeMethod<bool>('stopScript', {'pid': pid});
    return stopped ?? false;
  }

  Future<List<HubProcessInfo>> listProcesses() async {
    final raw = await _methodChannel.invokeMethod<List<dynamic>>('listProcesses');
    return (raw ?? const [])
        .map((item) => HubProcessInfo.fromMap(item as Map<dynamic, dynamic>))
        .toList(growable: false);
  }
}
