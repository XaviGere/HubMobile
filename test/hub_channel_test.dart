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

  test('parsea un paquete de catálogo instalado y verificado', () {
    final package = HubCatalogPackage.fromMap({
      'id': 'heartbeat',
      'name': 'Heartbeat',
      'type': 'script',
      'version': '0.2.0',
      'description': 'Script de prueba',
      'sizeBytes': 2048,
      'sha256': 'a' * 64,
      'file': 'packages/heartbeat-0.2.0.zip',
      'preinstall': true,
      'installedVersion': '0.2.0',
      'installedSha256': 'a' * 64,
      'shaVerified': true,
    });

    expect(package.id, 'heartbeat');
    expect(package.type, 'script');
    expect(package.sizeBytes, 2048);
    expect(package.preinstall, isTrue);
    expect(package.installed, isTrue);
    expect(package.hasUpdate, isFalse);
    expect(package.shaVerified, isTrue);
  });

  test('parsea un paquete de catálogo no instalado o con actualización', () {
    final notInstalled = HubCatalogPackage.fromMap({
      'id': 'backup_kv',
      'name': 'Backup KV',
      'type': 'script',
      'version': '0.9.0',
      'description': 'Backup nocturno',
      'sizeBytes': 4096.0,
      'sha256': 'b' * 64,
      'file': 'packages/backup_kv-0.9.0.zip',
    });
    final outdated = HubCatalogPackage.fromMap({
      'id': 'heartbeat',
      'name': 'Heartbeat',
      'type': 'script',
      'version': '0.2.0',
      'description': 'Script de prueba',
      'sizeBytes': 2048,
      'sha256': 'a' * 64,
      'file': 'packages/heartbeat-0.2.0.zip',
      'installedVersion': '0.1.0',
      'installedSha256': 'c' * 64,
      'shaVerified': false,
    });

    expect(notInstalled.installed, isFalse);
    expect(notInstalled.hasUpdate, isFalse);
    expect(notInstalled.sizeBytes, 4096);
    expect(outdated.installed, isTrue);
    expect(outdated.hasUpdate, isTrue);
    expect(outdated.shaVerified, isFalse);
  });

  test('parsea la lista de Mini-Apps instaladas desde el registro', () {
    final app = HubInstalledApp.fromMap({
      'id': 'panel_prueba',
      'name': 'Panel de Prueba',
      'type': 'app',
      'version': '0.1.0',
      'description': 'Mini-App de prueba',
      'sha256': 'd' * 64,
      'installedAt': 1730000000000,
      'sizeBytes': 5595.0,
      'permissions': ['kv_storage', 'invoke_scripts', 'notifications'],
    });

    expect(app.id, 'panel_prueba');
    expect(app.name, 'Panel de Prueba');
    expect(app.type, 'app');
    expect(app.version, '0.1.0');
    expect(app.sha256, 'd' * 64);
    expect(app.sizeBytes, 5595);
    expect(app.permissions, ['kv_storage', 'invoke_scripts', 'notifications']);
  });

  test(
    'usa valores seguros ante campos incompletos de Mini-Apps instaladas',
    () {
      final app = HubInstalledApp.fromMap({'id': 'panel_prueba'});

      expect(app.id, 'panel_prueba');
      expect(app.name, isEmpty);
      expect(app.type, isEmpty);
      expect(app.sizeBytes, 0);
      expect(app.permissions, isEmpty);
    },
  );
}
