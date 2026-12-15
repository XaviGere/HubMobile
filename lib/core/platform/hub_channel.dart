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
    this.downloadedBytes,
    this.totalBytes,
    this.telemetry,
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
      downloadedBytes: (map['downloadedBytes'] as num?)?.toInt(),
      totalBytes: (map['totalBytes'] as num?)?.toInt(),
      telemetry: map['type'] == 'telemetry' ? HubTelemetry.fromMap(map) : null,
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
  final int? downloadedBytes;
  final int? totalBytes;
  final HubTelemetry? telemetry;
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

class HubCatalogPackage {
  const HubCatalogPackage({
    required this.id,
    required this.name,
    required this.type,
    required this.version,
    required this.description,
    required this.sizeBytes,
    required this.sha256,
    required this.file,
    required this.preinstall,
    required this.shaVerified,
    this.installedVersion,
    this.installedSha256,
  });

  factory HubCatalogPackage.fromMap(Map<dynamic, dynamic> map) {
    return HubCatalogPackage(
      id: map['id'] as String? ?? '',
      name: map['name'] as String? ?? '',
      type: map['type'] as String? ?? '',
      version: map['version'] as String? ?? '',
      description: map['description'] as String? ?? '',
      sizeBytes: (map['sizeBytes'] as num?)?.toInt() ?? 0,
      sha256: map['sha256'] as String? ?? '',
      file: map['file'] as String? ?? '',
      preinstall: map['preinstall'] as bool? ?? false,
      installedVersion: map['installedVersion'] as String?,
      installedSha256: map['installedSha256'] as String?,
      shaVerified: map['shaVerified'] as bool? ?? false,
    );
  }

  final String id;
  final String name;
  final String type;
  final String version;
  final String description;
  final int sizeBytes;
  final String sha256;
  final String file;
  final bool preinstall;
  final String? installedVersion;
  final String? installedSha256;
  final bool shaVerified;

  bool get installed => installedVersion != null;
  bool get hasUpdate => installed && installedVersion != version;
}

class HubInstalledApp {
  const HubInstalledApp({
    required this.id,
    required this.name,
    required this.type,
    required this.version,
    required this.description,
    required this.sha256,
    required this.installedAt,
    required this.sizeBytes,
    required this.permissions,
  });

  factory HubInstalledApp.fromMap(Map<dynamic, dynamic> map) {
    return HubInstalledApp(
      id: map['id'] as String? ?? '',
      name: map['name'] as String? ?? '',
      type: map['type'] as String? ?? '',
      version: map['version'] as String? ?? '',
      description: map['description'] as String? ?? '',
      sha256: map['sha256'] as String? ?? '',
      installedAt: (map['installedAt'] as num?)?.toInt() ?? 0,
      sizeBytes: (map['sizeBytes'] as num?)?.toInt() ?? 0,
      permissions: (map['permissions'] as List<dynamic>? ?? const [])
          .whereType<String>()
          .toList(growable: false),
    );
  }

  final String id;
  final String name;
  final String type;
  final String version;
  final String description;
  final String sha256;
  final int installedAt;
  final int sizeBytes;
  final List<String> permissions;
}

class HubUpdateInfo {
  const HubUpdateInfo({
    required this.available,
    required this.currentBuild,
    required this.latestBuild,
    required this.sizeBytes,
    required this.publishedAt,
  });

  factory HubUpdateInfo.fromMap(Map<dynamic, dynamic> map) {
    return HubUpdateInfo(
      available: map['available'] as bool? ?? false,
      currentBuild: (map['currentBuild'] as num?)?.toInt() ?? 0,
      latestBuild: (map['latestBuild'] as num?)?.toInt() ?? 0,
      sizeBytes: (map['sizeBytes'] as num?)?.toInt() ?? 0,
      publishedAt: map['publishedAt'] as String? ?? '',
    );
  }

  final bool available;
  final int currentBuild;
  final int latestBuild;
  final int sizeBytes;
  final String publishedAt;
}

class HubUpdateResult {
  const HubUpdateResult({required this.status, required this.message});

  factory HubUpdateResult.fromMap(Map<dynamic, dynamic> map) {
    return HubUpdateResult(
      status: map['status'] as String? ?? 'error',
      message: map['message'] as String? ?? '',
    );
  }

  final String status;
  final String message;
}

class HubTelemetry {
  const HubTelemetry({
    required this.serviceActive,
    required this.workerRamMb,
    required this.ramLimitMb,
    required this.tempC,
    required this.currentMa,
    required this.baselineMa,
    required this.powerRatio,
    required this.calibrating,
  });

  factory HubTelemetry.fromMap(Map<dynamic, dynamic> map) {
    double num2d(String key) => (map[key] as num?)?.toDouble() ?? 0.0;
    return HubTelemetry(
      serviceActive: map['serviceActive'] as bool? ?? false,
      workerRamMb: num2d('workerRamMb'),
      ramLimitMb: num2d('ramLimitMb'),
      tempC: num2d('tempC'),
      currentMa: num2d('currentMa'),
      baselineMa: num2d('baselineMa'),
      powerRatio: num2d('powerRatio'),
      calibrating: map['calibrating'] as bool? ?? false,
    );
  }

  final bool serviceActive;
  final double workerRamMb;
  final double ramLimitMb;
  final double tempC;
  final double currentMa;
  final double baselineMa;
  final double powerRatio;
  final bool calibrating;
}

class HubChannel {
  HubChannel._();

  static final HubChannel instance = HubChannel._();

  static const _methodChannel = MethodChannel('com.modularhub.app/core');
  static const _eventChannel = EventChannel('com.modularhub.app/events');

  Stream<HubEvent> get events {
    return _eventChannel.receiveBroadcastStream().map(
      (event) => HubEvent.fromMap(event as Map<dynamic, dynamic>),
    );
  }

  Future<int> startScript(
    String moduleId, [
    Map<String, dynamic> args = const {},
  ]) async {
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
    final stopped = await _methodChannel.invokeMethod<bool>('stopScript', {
      'pid': pid,
    });
    return stopped ?? false;
  }

  Future<List<HubProcessInfo>> listProcesses() async {
    final raw = await _methodChannel.invokeMethod<List<dynamic>>(
      'listProcesses',
    );
    return (raw ?? const [])
        .map((item) => HubProcessInfo.fromMap(item as Map<dynamic, dynamic>))
        .toList(growable: false);
  }

  Future<List<HubCatalogPackage>> listCatalog() async {
    final raw = await _methodChannel.invokeMethod<List<dynamic>>('listCatalog');
    return (raw ?? const [])
        .map((item) => HubCatalogPackage.fromMap(item as Map<dynamic, dynamic>))
        .toList(growable: false);
  }

  Future<bool> installPackage(String moduleId) async {
    final installed = await _methodChannel.invokeMethod<bool>(
      'installPackage',
      {'moduleId': moduleId},
    );
    return installed ?? false;
  }

  Future<bool> uninstallPackage(
    String moduleId, {
    bool deleteData = false,
  }) async {
    final uninstalled = await _methodChannel.invokeMethod<bool>(
      'uninstallPackage',
      {'moduleId': moduleId, 'deleteData': deleteData},
    );
    return uninstalled ?? false;
  }

  Future<List<HubInstalledApp>> listInstalledApps() async {
    final raw = await _methodChannel.invokeMethod<List<dynamic>>(
      'listInstalledApps',
    );
    return (raw ?? const [])
        .map((item) => HubInstalledApp.fromMap(item as Map<dynamic, dynamic>))
        .toList(growable: false);
  }

  Future<bool> clearPackageData(String moduleId) async {
    final cleared = await _methodChannel.invokeMethod<bool>(
      'clearPackageData',
      {'moduleId': moduleId},
    );
    return cleared ?? false;
  }

  /// Borra los archivos temporales del módulo y la caché compartida del
  /// WebView. Devuelve los bytes de temporales liberados.
  Future<int> clearModuleCache(String moduleId) async {
    final freed = await _methodChannel.invokeMethod<int>(
      'clearModuleCache',
      {'moduleId': moduleId},
    );
    return freed ?? 0;
  }

  /// Escribe el log en cacheDir/shared_logs/ y abre el share sheet de Android.
  Future<bool> shareLogFile(String moduleId, String content) async {
    final shared = await _methodChannel.invokeMethod<bool>(
      'shareLogFile',
      {'moduleId': moduleId, 'content': content},
    );
    return shared ?? false;
  }

  Future<bool> isIgnoringBatteryOptimizations() async {
    final value = await _methodChannel.invokeMethod<bool>(
      'isIgnoringBatteryOptimizations',
    );
    return value ?? false;
  }

  Future<bool> openBatteryOptimizationSettings() async {
    final opened = await _methodChannel.invokeMethod<bool>(
      'openBatteryOptimizationSettings',
    );
    return opened ?? false;
  }

  /// PSS total del proceso principal en MB (UI + WebViews de mini-apps).
  Future<double> getAppMemoryMb() async {
    final mb = await _methodChannel.invokeMethod<double>('getAppMemoryMb');
    return mb ?? 0;
  }

  Future<HubUpdateInfo> checkHubUpdate() async {
    final raw = await _methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'checkHubUpdate',
    );
    if (raw == null) {
      throw StateError('El core no devolvió información de actualización');
    }
    return HubUpdateInfo.fromMap(raw);
  }

  Future<HubUpdateResult> downloadAndInstallHubUpdate() async {
    final raw = await _methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'downloadAndInstallHubUpdate',
    );
    if (raw == null) {
      throw StateError('El core no devolvió el resultado de la actualización');
    }
    return HubUpdateResult.fromMap(raw);
  }

  Future<bool> openMiniApp(String moduleId) async {
    final opened = await _methodChannel.invokeMethod<bool>('openMiniApp', {
      'moduleId': moduleId,
    });
    return opened ?? false;
  }

  Future<bool> shutdownHub() async {
    final accepted = await _methodChannel.invokeMethod<bool>('shutdownHub');
    return accepted ?? false;
  }

  Future<bool> getKeepAliveEnabled() async {
    final enabled = await _methodChannel.invokeMethod<bool>(
      'getKeepAliveEnabled',
    );
    return enabled ?? false;
  }

  Future<bool> setKeepAliveEnabled(bool enabled) async {
    final applied = await _methodChannel.invokeMethod<bool>(
      'setKeepAliveEnabled',
      {'enabled': enabled},
    );
    return applied ?? false;
  }

  Future<HubTelemetry> getTelemetry() async {
    final raw = await _methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'getTelemetry',
    );
    if (raw == null) {
      throw StateError('El core no devolvió telemetría');
    }
    return HubTelemetry.fromMap(raw);
  }

  Future<Map<String, dynamic>> getWatchdogSettings() async {
    final raw = await _methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'getWatchdogSettings',
    );
    return (raw ?? const {}).map((k, v) => MapEntry(k.toString(), v));
  }

  Future<bool> setWatchdogSettings(Map<String, dynamic> settings) async {
    final applied = await _methodChannel.invokeMethod<bool>(
      'setWatchdogSettings',
      settings,
    );
    return applied ?? false;
  }

  /// "started" si empezó la medición en reposo, "modules_active" si hay
  /// que detener los módulos primero.
  Future<String> calibrateBaseline() async {
    final status = await _methodChannel.invokeMethod<String>(
      'calibrateBaseline',
    );
    return status ?? 'error';
  }

  Future<Map<String, dynamic>> getModuleConfig(String moduleId) async {
    final raw = await _methodChannel.invokeMethod<Map<dynamic, dynamic>>(
      'getModuleConfig',
      {'moduleId': moduleId},
    );
    return (raw ?? const {}).map((k, v) => MapEntry(k.toString(), v));
  }

  Future<bool> setModuleConfig(
    String moduleId,
    Map<String, dynamic> config,
  ) async {
    final applied = await _methodChannel.invokeMethod<bool>(
      'setModuleConfig',
      {'moduleId': moduleId, 'config': config},
    );
    return applied ?? false;
  }
}
