import 'package:flutter_test/flutter_test.dart';
import 'package:modular_hub/core/platform/hub_channel.dart';

void main() {
  test('parsea eventos de log del canal nativo', () {
    final event = HubEvent.fromMap({
      'type': 'log',
      'pid': 7,
      'moduleId': 'heartbeat',
      'level': 'DATA',
      'ts': 1730000000123,
      'msg': '{"count":5}',
    });

    expect(event.type, 'log');
    expect(event.pid, 7);
    expect(event.moduleId, 'heartbeat');
    expect(event.level, 'DATA');
    expect(event.ts, 1730000000123);
    expect(event.msg, '{"count":5}');
  });

  test('parsea eventos de estado del canal nativo', () {
    final event = HubEvent.fromMap({
      'type': 'state',
      'pid': 8,
      'moduleId': 'heartbeat',
      'state': 'CRASHED',
      'detail': 'RuntimeError',
      'ts': 1730000000999,
    });

    expect(event.type, 'state');
    expect(event.pid, 8);
    expect(event.state, 'CRASHED');
    expect(event.detail, 'RuntimeError');
    expect(event.level, isNull);
  });

  test('parsea procesos listados por el core', () {
    final process = HubProcessInfo.fromMap({
      'pid': 3,
      'moduleId': 'heartbeat',
      'kind': 'SCRIPT',
      'state': 'RUNNING',
      'startedAt': 1730000000000,
      'uptimeMs': 2500,
      'permissions': ['kv_storage'],
    });

    expect(process.pid, 3);
    expect(process.moduleId, 'heartbeat');
    expect(process.state, 'RUNNING');
    expect(process.uptimeMs, 2500);
    expect(process.permissions, ['kv_storage']);
  });
}
