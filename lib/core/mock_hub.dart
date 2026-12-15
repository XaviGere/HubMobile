import 'dart:async';
import 'dart:math';

import 'package:flutter/foundation.dart'
    show debugPrint, defaultTargetPlatform, kIsWeb, TargetPlatform;
import 'package:flutter/material.dart';
import 'package:flutter/services.dart' show PlatformException;

import 'platform/hub_channel.dart';

/// DEMO DE UI — estado simulado en memoria.
/// En la Fase 1 real esto se reemplaza por servicios tipados sobre
/// `core/platform/hub_channel.dart` (MethodChannel/EventChannel).

enum RunStatus { running, idle, crashed }

class LogLine {
  LogLine(this.time, this.level, this.msg);
  final DateTime time;
  final String level; // INFO, WARN, ERROR, DATA
  final String msg;
}

/// Umbrales individuales (null = usar umbral global).
class Thresholds {
  bool useGlobal = true;
  double maxRamMb = 150;
  double maxTempC = 42;
  double maxPowerRatio = 2.5;
}

class MiniApp {
  MiniApp({
    required this.id,
    required this.name,
    required this.version,
    required this.description,
    required this.icon,
    required this.color,
    required this.permissions,
    required this.storageMb,
    this.ramWhenActive = 60,
    this.sha256Override,
  });
  final String id, name, version, description;
  final IconData icon;
  final Color color;
  final List<String> permissions;
  final double storageMb;
  final double ramWhenActive;
  final String? sha256Override;
  bool active = false;
  final thresholds = Thresholds();
  String get sha256 => sha256Override ?? _fakeSha(id);
}

class HubScript {
  HubScript({
    required this.id,
    required this.name,
    required this.description,
    required this.status,
    required this.baseRam,
    required this.env,
    required this.permissions,
    this.retries = 0,
  });
  final String id, name, description;
  RunStatus status;
  int retries;
  int restarts = 0;
  Duration uptime = Duration.zero;
  final double baseRam;
  double ramMb = 0;
  int threads = 1;
  double cpuSeconds = 0;
  final Map<String, String> env;
  final List<String> permissions;
  final logs = <LogLine>[];
  final ramHistory = <double>[];
  int _tick = 0;

  // Config (UI-SPEC §3.3 Config)
  bool exclusive = false;
  String restartPolicy = 'on-failure';
  int maxRetries = 3;
  bool wakeLock = false;
  bool backgroundPriority = true;
  final thresholds = Thresholds();
}

class StorePackage {
  StorePackage(
    this.id,
    this.name,
    this.type,
    this.available,
    this.sizeKb, {
    this.installed,
    bool? shaVerified,
    this.sha256 = '',
  }) : shaVerified = shaVerified ?? installed != null;
  final String id, name, type, available; // type: APP | SCRIPT
  final int sizeKb;
  final String sha256;
  final bool shaVerified;
  String? installed;
  bool busy = false;
  bool get hasUpdate => installed != null && installed != available;
}

bool _usesNativeAndroidBackend() =>
    !kIsWeb && defaultTargetPlatform == TargetPlatform.android;

class HubState extends ChangeNotifier {
  HubState() {
    for (final s in scripts.where((s) => s.status == RunStatus.running)) {
      s.ramMb = s.baseRam;
      s.uptime = const Duration(minutes: 12, seconds: 31);
    }
    for (final crashed in scripts.where((s) => s.status == RunStatus.crashed)) {
      _log(crashed, 'ERROR', 'ConnectionError: HTTPSConnectionPool timeout');
      _log(crashed, 'WARN', 'Reintento ${crashed.retries}/3 agotado');
    }
    _timer = Timer.periodic(const Duration(seconds: 1), (_) => _tick());
    if (_useNativeBackend) {
      _coreEventSub = HubChannel.instance.events.listen(
        _onCoreEvent,
        onError: (Object error) {
          debugPrint('Canal de eventos nativo: $error');
          notifyListeners();
        },
      );
      unawaited(_bootstrapNativeModules());
    }
  }

  final _rnd = Random(7);
  Timer? _timer;
  final bool _useNativeBackend = _usesNativeAndroidBackend();
  bool get usesNativeBackend => _useNativeBackend;
  StreamSubscription<HubEvent>? _coreEventSub;
  Future<void>? _storeCatalogRefreshTail;
  final _scriptPids = <String, int>{};
  final _scriptStartedAt = <String, DateTime>{};

  // ---- Apariencia ----
  ThemeMode themeMode = ThemeMode.dark;
  void setTheme(ThemeMode m) {
    themeMode = m;
    notifyListeners();
  }

  // ---- Telemetría global ----
  int battery = 82;
  double tempC = 34.6;
  double powerPct = 4;
  final double runtimeBaseRam = 38;

  // ---- Telemetría real del Watchdog nativo ----
  double workerRamMb = 0;
  bool nativeServiceActive = false;
  double currentMa = 0;
  double baselineMa = 0;
  double powerRatio = 0;
  bool calibratingBaseline = false;

  /// RAM total real usada por `:python_worker` (o simulada en modo demo).
  double get displayRamUsed => _useNativeBackend ? workerRamMb : ramUsed;

  /// Porcentaje de consumo sobre la línea base (+X%).
  double get displayPowerPct =>
      _useNativeBackend ? (powerRatio - 1) * 100 : powerPct;

  // ---- Umbrales globales (Perfil) ----
  double globalRamLimit = 400;
  double globalMaxTemp = 42;
  String tempAction = 'Alertar';
  double globalPowerRatio = 2.5;
  int graceSeconds = 60;
  void touch() => notifyListeners();

  // ---- Segundo plano / Apagar Hub ----
  bool keepAliveEnabled = false;
  bool keepAliveLoaded = false;

  Future<void> loadKeepAlive() async {
    if (!_useNativeBackend) {
      keepAliveLoaded = true;
      return;
    }
    try {
      keepAliveEnabled = await HubChannel.instance.getKeepAliveEnabled();
    } catch (error) {
      debugPrint('No se pudo leer el ajuste de segundo plano: $error');
    }
    keepAliveLoaded = true;
    notifyListeners();
  }

  Future<void> setKeepAlive(bool enabled) async {
    keepAliveEnabled = enabled;
    notifyListeners();
    if (!_useNativeBackend) return;
    try {
      await HubChannel.instance.setKeepAliveEnabled(enabled);
    } catch (error) {
      debugPrint('No se pudo guardar el ajuste de segundo plano: $error');
    }
  }

  /// "Apagar Hub": detiene scripts, cierra mini-apps y apaga el servicio.
  Future<void> shutdownHub() async {
    killAll();
    if (!_useNativeBackend) return;
    try {
      await HubChannel.instance.shutdownHub();
    } catch (error) {
      debugPrint('No se pudo apagar el Hub: $error');
    }
  }

  // ---- Umbrales del Watchdog: persistencia real en el proceso principal ----
  static const _actionToNative = {
    'Alertar': 'warn',
    'Reducir prioridad': 'throttle',
    'Pausar no críticos': 'stop',
  };
  static const _actionFromNative = {
    'warn': 'Alertar',
    'throttle': 'Reducir prioridad',
    'stop': 'Pausar no críticos',
  };

  Future<void> loadWatchdogSettings() async {
    if (!_useNativeBackend) return;
    try {
      final s = await HubChannel.instance.getWatchdogSettings();
      globalRamLimit = (s['ramLimitMb'] as num?)?.toDouble() ?? globalRamLimit;
      globalMaxTemp = (s['maxTempC'] as num?)?.toDouble() ?? globalMaxTemp;
      globalPowerRatio =
          (s['powerRatio'] as num?)?.toDouble() ?? globalPowerRatio;
      graceSeconds = (s['gracePeriodSec'] as num?)?.toInt() ?? graceSeconds;
      tempAction = _actionFromNative[s['thresholdAction']] ?? tempAction;
      baselineMa = (s['baselineMa'] as num?)?.toDouble() ?? baselineMa;
      notifyListeners();
    } catch (error) {
      debugPrint('No se pudieron cargar los umbrales nativos: $error');
    }
  }

  /// Persiste los umbrales globales actuales en el proceso principal.
  Future<void> persistWatchdogSettings() async {
    if (!_useNativeBackend) return;
    try {
      await HubChannel.instance.setWatchdogSettings({
        'ramLimitMb': globalRamLimit.round(),
        'maxTempC': globalMaxTemp,
        'powerRatio': globalPowerRatio,
        'gracePeriodSec': graceSeconds,
        'thresholdAction': _actionToNative[tempAction] ?? 'warn',
      });
    } catch (error) {
      debugPrint('No se pudieron persistir los umbrales: $error');
    }
  }

  // ---- Config de ejecución por módulo (persistida en el proceso principal) ----

  Map<String, dynamic> _configMapFor({
    bool? exclusive,
    String? restartPolicy,
    int? maxRetries,
    bool? wakeLock,
    bool? backgroundPriority,
    required Thresholds thresholds,
  }) {
    final map = <String, dynamic>{
      'useGlobalThresholds': thresholds.useGlobal,
      'maxRamMb': thresholds.maxRamMb,
      'maxTempC': thresholds.maxTempC,
      'maxPowerRatio': thresholds.maxPowerRatio,
    };
    if (exclusive != null) map['exclusive'] = exclusive;
    if (restartPolicy != null) map['restartPolicy'] = restartPolicy;
    if (maxRetries != null) map['maxRetries'] = maxRetries;
    if (wakeLock != null) map['wakeLock'] = wakeLock;
    if (backgroundPriority != null) map['backgroundPriority'] = backgroundPriority;
    return map;
  }

  /// Carga la config persistida del script (si existe) sobre sus campos.
  Future<void> loadScriptConfig(HubScript s) async {
    if (!_useNativeBackend) return;
    try {
      final config = await HubChannel.instance.getModuleConfig(s.id);
      if (config.isEmpty) return;
      s.exclusive = config['exclusive'] as bool? ?? s.exclusive;
      s.restartPolicy = config['restartPolicy'] as String? ?? s.restartPolicy;
      s.maxRetries = (config['maxRetries'] as num?)?.toInt() ?? s.maxRetries;
      s.wakeLock = config['wakeLock'] as bool? ?? s.wakeLock;
      s.backgroundPriority =
          config['backgroundPriority'] as bool? ?? s.backgroundPriority;
      _applyThresholds(s.thresholds, config);
      notifyListeners();
    } catch (error) {
      debugPrint('No se pudo cargar la config de ${s.id}: $error');
    }
  }

  void _applyThresholds(Thresholds t, Map<String, dynamic> config) {
    if (config.containsKey('useGlobalThresholds')) {
      t.useGlobal = config['useGlobalThresholds'] as bool? ?? t.useGlobal;
    }
    t.maxRamMb = (config['maxRamMb'] as num?)?.toDouble() ?? t.maxRamMb;
    t.maxTempC = (config['maxTempC'] as num?)?.toDouble() ?? t.maxTempC;
    t.maxPowerRatio =
        (config['maxPowerRatio'] as num?)?.toDouble() ?? t.maxPowerRatio;
  }

  /// Persiste la config de ejecución del script en el proceso principal.
  Future<void> persistScriptConfig(HubScript s) async {
    if (!_useNativeBackend) return;
    try {
      await HubChannel.instance.setModuleConfig(
        s.id,
        _configMapFor(
          exclusive: s.exclusive,
          restartPolicy: s.restartPolicy,
          maxRetries: s.maxRetries,
          wakeLock: s.wakeLock,
          backgroundPriority: s.backgroundPriority,
          thresholds: s.thresholds,
        ),
      );
    } catch (error) {
      debugPrint('No se pudo persistir la config de ${s.id}: $error');
    }
  }

  /// Carga los umbrales individuales persistidos de una mini-app.
  Future<void> loadAppThresholds(MiniApp app) async {
    if (!_useNativeBackend) return;
    try {
      final config = await HubChannel.instance.getModuleConfig(app.id);
      if (config.isEmpty) return;
      _applyThresholds(app.thresholds, config);
      notifyListeners();
    } catch (error) {
      debugPrint('No se pudieron cargar los umbrales de ${app.id}: $error');
    }
  }

  /// Persiste los umbrales individuales de una mini-app.
  Future<void> persistAppThresholds(MiniApp app) async {
    if (!_useNativeBackend) return;
    try {
      await HubChannel.instance.setModuleConfig(
        app.id,
        _configMapFor(thresholds: app.thresholds),
      );
    } catch (error) {
      debugPrint('No se pudieron persistir los umbrales de ${app.id}: $error');
    }
  }

  // ---- Acciones reales de mantenimiento (subtarea Fase 1) ----

  /// Limpia la caché del módulo: temporales propios + caché compartida del
  /// WebView (Android no permite limpiar por origen; ver ARCHITECTURE §4).
  Future<bool> clearModuleCache(MiniApp app) async {
    if (!_useNativeBackend) return true; // MockHub: comportamiento simulado
    try {
      await HubChannel.instance.clearModuleCache(app.id);
      return true;
    } catch (error) {
      debugPrint('No se pudo limpiar la caché de ${app.id}: $error');
      return false;
    }
  }

  /// Genera el .log en cacheDir/shared_logs/ y abre el share sheet de Android.
  Future<bool> exportScriptLogs(HubScript s) async {
    final buffer = StringBuffer()
      ..writeln('# Log de ${s.name} (${s.id})')
      ..writeln('# Exportado: ${DateTime.now().toIso8601String()}')
      ..writeln();
    for (final line in s.logs) {
      buffer.writeln(
        '[${line.time.toIso8601String()}] ${line.level.padRight(5)} ${line.msg}',
      );
    }
    if (!_useNativeBackend) {
      debugPrint('exportScriptLogs (demo): ${s.logs.length} líneas');
      return true;
    }
    try {
      return await HubChannel.instance.shareLogFile(s.id, buffer.toString());
    } catch (error) {
      debugPrint('No se pudo exportar el log de ${s.id}: $error');
      return false;
    }
  }

  Future<bool> isIgnoringBatteryOptimizations() async {
    if (!_useNativeBackend) return false;
    try {
      return await HubChannel.instance.isIgnoringBatteryOptimizations();
    } catch (error) {
      debugPrint('No se pudo leer el estado de Doze: $error');
      return false;
    }
  }

  Future<bool> openBatteryOptimizationSettings() async {
    if (!_useNativeBackend) return false;
    try {
      return await HubChannel.instance.openBatteryOptimizationSettings();
    } catch (error) {
      debugPrint('No se pudo abrir ajustes de batería: $error');
      return false;
    }
  }

  /// PSS real del proceso principal en MB (incluye WebViews de mini-apps;
  /// no se puede atribuir memoria por mini-app al compartir proceso).
  Future<double> mainProcessMemoryMb() async {
    if (!_useNativeBackend) return 0;
    try {
      return await HubChannel.instance.getAppMemoryMb();
    } catch (error) {
      debugPrint('No se pudo leer la memoria del proceso: $error');
      return 0;
    }
  }

  /// Inicia la calibración de línea base en reposo (~30 s).
  /// Devuelve null si arrancó, o un mensaje de error para mostrar.
  Future<String?> calibrateBaseline() async {
    if (!_useNativeBackend) {
      calibratingBaseline = true;
      notifyListeners();
      await Future<void>.delayed(const Duration(milliseconds: 800));
      calibratingBaseline = false;
      baselineMa = 210;
      notifyListeners();
      return null;
    }
    try {
      final status = await HubChannel.instance.calibrateBaseline();
      if (status == 'modules_active') {
        return 'Detené los scripts y mini-apps activos antes de calibrar';
      }
      if (status != 'started') {
        return 'No se pudo iniciar la calibración ($status)';
      }
      calibratingBaseline = true;
      notifyListeners();
      return null;
    } catch (error) {
      debugPrint('No se pudo calibrar la línea base: $error');
      return 'Error al calibrar: $error';
    }
  }

  // ---- Actualización del Hub ----
  HubUpdateInfo? hubUpdate;
  bool checkingHubUpdate = false;
  bool downloadingHubUpdate = false;
  int hubUpdateDownloadedBytes = 0;
  int hubUpdateTotalBytes = 0;
  String hubUpdateInstallState = 'idle';
  String? hubUpdateMessage;

  double? get hubUpdateProgress {
    if (hubUpdateTotalBytes <= 0) return null;
    return (hubUpdateDownloadedBytes / hubUpdateTotalBytes)
        .clamp(0.0, 1.0)
        .toDouble();
  }

  Future<HubUpdateInfo?> checkHubUpdate() async {
    if (!_useNativeBackend || checkingHubUpdate) return hubUpdate;
    checkingHubUpdate = true;
    notifyListeners();
    try {
      final info = await HubChannel.instance.checkHubUpdate();
      hubUpdate = info;
      hubUpdateMessage = null;
      return info;
    } catch (error) {
      hubUpdateMessage = _describePlatformError(error);
      debugPrint('No se pudo buscar actualización del Hub: $error');
      return null;
    } finally {
      checkingHubUpdate = false;
      notifyListeners();
    }
  }

  Future<HubUpdateResult?> downloadAndInstallHubUpdate() async {
    if (!_useNativeBackend || downloadingHubUpdate) return null;
    downloadingHubUpdate = true;
    hubUpdateDownloadedBytes = 0;
    hubUpdateTotalBytes = hubUpdate?.sizeBytes ?? 0;
    hubUpdateInstallState = 'downloading';
    hubUpdateMessage = null;
    notifyListeners();
    try {
      final result = await HubChannel.instance.downloadAndInstallHubUpdate();
      hubUpdateInstallState = result.status;
      hubUpdateMessage = result.message;
      return result;
    } catch (error) {
      hubUpdateInstallState = 'error';
      hubUpdateMessage = _describePlatformError(error);
      debugPrint('No se pudo descargar o instalar la actualización: $error');
      return null;
    } finally {
      downloadingHubUpdate = false;
      notifyListeners();
    }
  }

  bool get serviceActive =>
      scripts.any((s) => s.status == RunStatus.running) ||
      apps.any((a) => a.active);

  double get ramUsed {
    if (!serviceActive) return 0;
    return runtimeBaseRam +
        scripts
            .where((s) => s.status == RunStatus.running)
            .fold(0.0, (a, s) => a + s.ramMb) +
        apps.where((a) => a.active).fold(0.0, (a, x) => a + x.ramWhenActive);
  }

  final apps = _usesNativeAndroidBackend()
      ? <MiniApp>[]
      : <MiniApp>[
          MiniApp(
            id: 'panel_prueba',
            name: 'Panel de prueba',
            version: '0.1.0',
            description: 'Mini-App de prueba: telemetría, notas en KV y lanzador del script Heartbeat.',
            icon: Icons.dashboard_rounded,
            color: const Color(0xFF6366F1),
            permissions: ['kv_storage', 'invoke_scripts', 'notifications'],
            storageMb: 0.4,
          ),
          MiniApp(
            id: 'mapa_comercios',
            name: 'Mapa Comercios',
            version: '1.2.0',
            description:
                'Prospección territorial y estado de visitas comerciales.',
            icon: Icons.map_rounded,
            color: const Color(0xFF0EA5E9),
            permissions: ['gps', 'kv_storage', 'mqtt', 'invoke_scripts'],
            storageMb: 12.8,
            ramWhenActive: 92,
          ),
          MiniApp(
            id: 'notas',
            name: 'Notas',
            version: '0.3.2',
            description: 'Notas rápidas guardadas en el KV local.',
            icon: Icons.sticky_note_2_rounded,
            color: const Color(0xFFF59E0B),
            permissions: ['kv_storage'],
            storageMb: 1.1,
          ),
          MiniApp(
            id: 'control_esp32',
            name: 'Control ESP32',
            version: '0.2.0',
            description: 'Panel de relés y sensores para placas ESP32.',
            icon: Icons.developer_board_rounded,
            color: const Color(0xFF22C55E),
            permissions: ['mqtt', 'notifications'],
            storageMb: 0.7,
          ),
        ];

  final scripts = _usesNativeAndroidBackend()
      ? <HubScript>[]
      : <HubScript>[
          HubScript(
            id: 'heartbeat',
            name: 'Heartbeat',
            description: 'Script de prueba: cuenta latidos, guarda el contador en KV y emite logs en los 4 niveles.',
            status: RunStatus.running,
            baseRam: 24,
            env: {'INTERVAL_SEC': '1', 'LOG_LEVEL': 'INFO'},
            permissions: ['kv_storage'],
          ),
          HubScript(
            id: 'sensor_poller',
            name: 'Sensor Poller',
            description:
                'Lee temperatura y humedad de un ESP32 y publica el promedio.',
            status: RunStatus.idle,
            baseRam: 31,
            env: {
              'ESP32_HOST': 'esp32-patio.local',
              'MQTT_TOKEN': 'sk-live-91ab',
            },
            permissions: ['mqtt', 'kv_storage'],
          ),
          HubScript(
            id: 'scraper_precios',
            name: 'Scraper Precios',
            description:
                'Descarga listas de precios de proveedores y detecta cambios.',
            status: RunStatus.crashed,
            retries: 3,
            baseRam: 58,
            env: {
              'PROVIDER_URL': 'https://proveedor.example',
              'API_KEY': 'abc123secret',
            },
            permissions: ['kv_storage', 'notifications'],
          ),
        ];

  final packages = _usesNativeAndroidBackend()
      ? <StorePackage>[]
      : <StorePackage>[
          StorePackage(
            'panel_prueba',
            'Panel de prueba',
            'APP',
            '0.1.0',
            84,
            installed: '0.1.0',
          ),
          StorePackage(
            'mapa_comercios',
            'Mapa Comercios',
            'APP',
            '1.3.0',
            1840,
            installed: '1.2.0',
          ),
          StorePackage(
            'notas',
            'Notas',
            'APP',
            '0.3.2',
            120,
            installed: '0.3.2',
          ),
          StorePackage(
            'control_esp32',
            'Control ESP32',
            'APP',
            '0.2.0',
            210,
            installed: '0.2.0',
          ),
          StorePackage(
            'calc_consumo',
            'Calculadora de Consumo',
            'APP',
            '1.0.0',
            96,
          ),
          StorePackage(
            'heartbeat',
            'Heartbeat',
            'SCRIPT',
            '0.1.0',
            4,
            installed: '0.1.0',
          ),
          StorePackage(
            'sensor_poller',
            'Sensor Poller',
            'SCRIPT',
            '0.4.0',
            9,
            installed: '0.4.0',
          ),
          StorePackage(
            'scraper_precios',
            'Scraper Precios',
            'SCRIPT',
            '1.1.0',
            14,
            installed: '1.0.2',
          ),
          StorePackage('backup_kv', 'Backup KV Nocturno', 'SCRIPT', '0.9.0', 6),
        ];

  // ---- Acciones de scripts ----
  void start(HubScript s) {
    if (s.status == RunStatus.running) return;
    s.status = RunStatus.running;
    s.uptime = Duration.zero;
    s.retries = 0;
    s.ramMb = s.baseRam * 0.6;
    if (_useNativeBackend) {
      unawaited(_startRealScript(s));
    } else {
      _log(s, 'INFO', 'Proceso iniciado (pid ${1000 + _rnd.nextInt(8999)})');
    }
    notifyListeners();
  }

  void stop(HubScript s) {
    if (s.status != RunStatus.running) return;
    if (_useNativeBackend) {
      unawaited(_stopRealScript(s));
      return;
    }
    s.status = RunStatus.idle;
    s.ramMb = 0;
    _log(s, 'INFO', 'hub.is_cancelled() → True. Detenido limpiamente.');
    notifyListeners();
  }

  void restart(HubScript s) {
    if (_useNativeBackend) {
      s.restarts++;
      unawaited(_restartRealScript(s));
      return;
    }
    stop(s);
    s.restarts++;
    start(s);
  }

  void killAll() {
    for (final s in scripts.where((s) => s.status == RunStatus.running)) {
      if (_useNativeBackend) {
        unawaited(_stopRealScript(s));
        continue;
      }
      s.status = RunStatus.idle;
      s.ramMb = 0;
      _log(s, 'WARN', 'KILL ALL: worker reiniciado por el usuario');
    }
    for (final a in apps) {
      a.active = false;
    }
    notifyListeners();
  }

  void clearLogs() {
    for (final s in scripts) {
      s.logs.clear();
    }
    notifyListeners();
  }

  void setAppActive(MiniApp a, bool v) {
    a.active = v;
    notifyListeners();
  }

  Future<void> refreshStoreCatalog() {
    if (!_useNativeBackend) return Future<void>.value();
    final tail = _storeCatalogRefreshTail ?? Future<void>.value();
    final next = tail.then((_) => _refreshStoreCatalogNow());
    _storeCatalogRefreshTail = next;
    return next;
  }

  Future<void> _refreshStoreCatalogNow() async {
    try {
      final catalog = await HubChannel.instance.listCatalog();
      final busyIds = packages.where((p) => p.busy).map((p) => p.id).toSet();
      final refreshed = catalog
          .map((item) {
            final package = StorePackage(
              item.id,
              item.name,
              item.type.toUpperCase(),
              item.version,
              (item.sizeBytes / 1024).ceil(),
              installed: item.installedVersion,
              shaVerified: item.shaVerified,
              sha256: item.sha256,
            );
            package.busy = busyIds.contains(item.id);
            return package;
          })
          .toList(growable: false);
      packages
        ..clear()
        ..addAll(refreshed);
      _syncInstalledScripts(catalog);
      notifyListeners();
    } catch (error) {
      debugPrint('No se pudo cargar el catálogo nativo: $error');
    }
  }

  Future<void> _bootstrapNativeModules() async {
    await refreshStoreCatalog();
    await refreshInstalledApps();
    await refreshScriptProcesses();
    await loadKeepAlive();
    await loadWatchdogSettings();
    unawaited(_refreshTelemetryOnce());
  }

  Future<void> _refreshTelemetryOnce() async {
    if (!_useNativeBackend) return;
    try {
      final t = await HubChannel.instance.getTelemetry();
      workerRamMb = t.workerRamMb;
      nativeServiceActive = t.serviceActive;
      if (t.tempC > 0) tempC = t.tempC;
      currentMa = t.currentMa;
      baselineMa = t.baselineMa;
      powerRatio = t.powerRatio;
      calibratingBaseline = t.calibrating;
      notifyListeners();
    } catch (error) {
      debugPrint('No se pudo leer la telemetría nativa: $error');
    }
  }

  void _syncInstalledScripts(List<HubCatalogPackage> catalog) {
    final installed = catalog
        .where(
          (item) =>
              item.type.toLowerCase() == 'script' &&
              item.installedVersion != null,
        )
        .toList(growable: false);
    final previousById = {for (final script in scripts) script.id: script};
    final synced = <HubScript>[
      for (final item in installed)
        _scriptFromCatalog(item, previousById[item.id]),
    ];
    scripts
      ..clear()
      ..addAll(synced);
    final installedIds = installed.map((item) => item.id).toSet();
    _scriptPids.removeWhere((id, _) => !installedIds.contains(id));
    _scriptStartedAt.removeWhere((id, _) => !installedIds.contains(id));
  }

  HubScript _scriptFromCatalog(HubCatalogPackage item, HubScript? previous) {
    if (previous == null) {
      return HubScript(
        id: item.id,
        name: item.name,
        description: item.description,
        status: RunStatus.idle,
        baseRam: 24,
        env: const {},
        permissions: const [],
      );
    }
    return previous;
  }

  Future<void> refreshScriptProcesses() async {
    if (!_useNativeBackend) return;
    try {
      final processes = await HubChannel.instance.listProcesses();
      final runningByModule = <String, HubProcessInfo>{
        for (final process in processes.where(
          (process) => process.kind == 'SCRIPT' && process.state == 'RUNNING',
        ))
          process.moduleId: process,
      };
      var changed = false;
      for (final script in scripts) {
        final process = runningByModule[script.id];
        if (process == null) continue;
        _scriptPids[script.id] = process.pid;
        final startedAt = process.startedAt > 0
            ? DateTime.fromMillisecondsSinceEpoch(process.startedAt)
            : DateTime.now().subtract(Duration(milliseconds: process.uptimeMs));
        _scriptStartedAt[script.id] = startedAt;
        script.uptime = DateTime.now().difference(startedAt);
        if (script.status != RunStatus.running) {
          script.status = RunStatus.running;
          script.ramMb = script.baseRam * 0.6;
          changed = true;
        }
      }
      if (changed) notifyListeners();
    } catch (error) {
      debugPrint('No se pudieron conciliar los procesos de scripts: $error');
    }
  }

  Future<void> refreshInstalledApps() async {
    if (!_useNativeBackend) return;
    try {
      final installed = await HubChannel.instance.listInstalledApps();
      final miniApps = installed
          .map((item) {
            return MiniApp(
              id: item.id,
              name: item.name,
              version: item.version,
              description: item.description,
              icon: _iconForMiniApp(item.id),
              color: _colorForMiniApp(item.id),
              permissions: item.permissions,
              storageMb: item.sizeBytes / (1024 * 1024),
              sha256Override: item.sha256,
            );
          })
          .toList(growable: false);
      apps
        ..clear()
        ..addAll(miniApps);
      notifyListeners();
    } catch (error) {
      debugPrint('No se pudo cargar la lista de Mini-Apps instaladas: $error');
    }
  }

  IconData _iconForMiniApp(String id) {
    switch (id) {
      case 'panel_prueba':
        return Icons.dashboard_rounded;
      case 'mapa_comercios':
        return Icons.map_rounded;
      case 'control_esp32':
        return Icons.developer_board_rounded;
      case 'notas':
        return Icons.sticky_note_2_rounded;
      default:
        return Icons.apps_rounded;
    }
  }

  Color _colorForMiniApp(String id) {
    switch (id) {
      case 'panel_prueba':
        return const Color(0xFF6366F1);
      case 'mapa_comercios':
        return const Color(0xFF0EA5E9);
      case 'control_esp32':
        return const Color(0xFF22C55E);
      case 'notas':
        return const Color(0xFFF59E0B);
      default:
        return const Color(0xFF818CF8);
    }
  }

  Future<bool> openMiniApp(MiniApp app) async {
    if (!_useNativeBackend) return true;
    try {
      final opened = await HubChannel.instance.openMiniApp(app.id);
      if (!opened) {
        debugPrint('El core no confirmó la apertura de ${app.id}');
      }
      return opened;
    } catch (error) {
      debugPrint('No se pudo abrir la Mini-App ${app.id}: $error');
      return false;
    }
  }

  Future<bool> clearAppData(MiniApp app) async {
    if (!_useNativeBackend) return true;
    try {
      return await HubChannel.instance.clearPackageData(app.id);
    } catch (error) {
      debugPrint('No se pudieron borrar los datos de ${app.id}: $error');
      return false;
    }
  }

  Future<bool> uninstallPackage(
    String moduleId, {
    bool deleteData = false,
  }) async {
    if (!_useNativeBackend) {
      for (final package in packages.where((item) => item.id == moduleId)) {
        package.installed = null;
      }
      apps.removeWhere((item) => item.id == moduleId);
      scripts.removeWhere((item) => item.id == moduleId);
      notifyListeners();
      return true;
    }
    try {
      final removed = await HubChannel.instance.uninstallPackage(
        moduleId,
        deleteData: deleteData,
      );
      if (removed) {
        await refreshStoreCatalog();
        await refreshInstalledApps();
        await refreshScriptProcesses();
      }
      return removed;
    } catch (error) {
      debugPrint('No se pudo desinstalar $moduleId: $error');
      return false;
    }
  }

  Future<bool> uninstallApp(MiniApp app, {bool deleteData = false}) {
    return uninstallPackage(app.id, deleteData: deleteData);
  }

  Future<void> install(StorePackage p) async {
    if (p.busy) return;
    p.busy = true;
    notifyListeners();
    try {
      if (_useNativeBackend) {
        final installed = await HubChannel.instance.installPackage(p.id);
        if (!installed) {
          throw StateError('El core no confirmó la instalación de ${p.id}');
        }
        _setPackageBusy(p.id, false);
        await refreshStoreCatalog();
        await refreshInstalledApps();
      } else {
        await Future<void>.delayed(const Duration(milliseconds: 1200));
        p.installed = p.available;
      }
    } catch (error) {
      debugPrint('No se pudo instalar ${p.id}: $error');
    } finally {
      _setPackageBusy(p.id, false);
      p.busy = false;
      notifyListeners();
    }
  }

  void _setPackageBusy(String packageId, bool busy) {
    for (final package in packages.where((item) => item.id == packageId)) {
      package.busy = busy;
    }
  }

  Future<void> _startRealScript(HubScript s) async {
    try {
      _scriptPids.remove(s.id);
      _scriptStartedAt.remove(s.id);
      final pid = await HubChannel.instance.startScript(s.id);
      _scriptPids[s.id] = pid;
      var startedAt = DateTime.now();
      final processes = await HubChannel.instance.listProcesses();
      for (final process in processes) {
        if (process.pid == pid && process.startedAt > 0) {
          startedAt = DateTime.fromMillisecondsSinceEpoch(process.startedAt);
        }
      }
      _scriptStartedAt[s.id] = startedAt;
      s.uptime = DateTime.now().difference(startedAt);
    } catch (error) {
      s.status = RunStatus.crashed;
      s.ramMb = 0;
      _log(s, 'ERROR', 'No se pudo iniciar en el worker nativo: $error');
    }
    notifyListeners();
  }

  Future<void> _stopRealScript(HubScript s) async {
    var pid = _scriptPids[s.id];
    if (pid == null) {
      try {
        final processes = await HubChannel.instance.listProcesses();
        for (final process in processes) {
          if (process.moduleId == s.id &&
              process.kind == 'SCRIPT' &&
              process.state == 'RUNNING') {
            pid = process.pid;
            _scriptPids[s.id] = pid;
            break;
          }
        }
      } catch (error) {
        _log(s, 'ERROR', 'No se pudo localizar el proceso nativo: $error');
      }
    }
    if (pid == null) {
      s.status = RunStatus.idle;
      s.ramMb = 0;
      notifyListeners();
      return;
    }
    try {
      final accepted = await HubChannel.instance.stopScript(pid);
      if (!accepted) {
        _log(s, 'ERROR', 'El worker nativo no aceptó la detención');
      }
    } catch (error) {
      _log(s, 'ERROR', 'No se pudo detener en el worker nativo: $error');
    }
    notifyListeners();
  }

  Future<void> _restartRealScript(HubScript s) async {
    if (s.status == RunStatus.running) {
      await _stopRealScript(s);
      final deadline = DateTime.now().add(const Duration(seconds: 5));
      while (s.status == RunStatus.running &&
          DateTime.now().isBefore(deadline)) {
        await Future<void>.delayed(const Duration(milliseconds: 150));
      }
      if (s.status == RunStatus.running) {
        _log(
          s,
          'ERROR',
          'No se pudo reiniciar: el proceso anterior sigue activo',
        );
        notifyListeners();
        return;
      }
    }
    s.status = RunStatus.running;
    s.uptime = Duration.zero;
    s.ramMb = s.baseRam * 0.6;
    notifyListeners();
    await _startRealScript(s);
  }

  void _onCoreEvent(HubEvent event) {
    if (event.type == 'catalog') {
      unawaited(refreshStoreCatalog());
      unawaited(refreshInstalledApps());
      return;
    }
    if (event.type == 'hub_update') {
      _onHubUpdateEvent(event);
      return;
    }
    if (event.type == 'telemetry') {
      _onTelemetryEvent(event);
      return;
    }
    _onScriptEvent(event);
  }

  void _onTelemetryEvent(HubEvent event) {
    final t = event.telemetry;
    if (t == null) return;
    workerRamMb = t.workerRamMb;
    nativeServiceActive = t.serviceActive;
    tempC = t.tempC > 0 ? t.tempC : tempC;
    currentMa = t.currentMa;
    baselineMa = t.baselineMa;
    powerRatio = t.powerRatio;
    calibratingBaseline = t.calibrating;
    notifyListeners();
  }

  void _onHubUpdateEvent(HubEvent event) {
    final state = event.state ?? '';
    hubUpdateInstallState = state;
    if (state == 'downloading') {
      hubUpdateDownloadedBytes =
          event.downloadedBytes ?? hubUpdateDownloadedBytes;
      hubUpdateTotalBytes = event.totalBytes ?? hubUpdateTotalBytes;
    } else if ((event.detail ?? '').isNotEmpty) {
      hubUpdateMessage = event.detail;
    }
    notifyListeners();
  }

  void _onScriptEvent(HubEvent event) {
    if (!_useNativeBackend) return;
    HubScript? script;
    for (final item in scripts) {
      if (item.id == event.moduleId) {
        script = item;
        break;
      }
    }
    final s = script;
    if (s == null) return;
    final knownPid = _scriptPids[event.moduleId];
    if (knownPid != null && event.pid != knownPid) return;

    if (event.type == 'log') {
      _log(s, event.level ?? 'INFO', event.msg ?? '');
      notifyListeners();
      return;
    }
    if (event.type != 'state') return;

    switch (event.state) {
      case 'RUNNING':
        s.status = RunStatus.running;
        _scriptPids[event.moduleId] = event.pid;
        _scriptStartedAt[event.moduleId] ??= DateTime.now();
      case 'STOPPED':
      case 'IDLE':
        s.status = RunStatus.idle;
        s.ramMb = 0;
        _scriptPids.remove(event.moduleId);
        _scriptStartedAt.remove(event.moduleId);
      case 'CRASHED':
        s.status = RunStatus.crashed;
        s.ramMb = 0;
        s.retries++;
        _scriptPids.remove(event.moduleId);
        _scriptStartedAt.remove(event.moduleId);
    }
    notifyListeners();
  }

  // ---- Simulación ----
  void _log(HubScript s, String level, String msg) {
    s.logs.add(LogLine(DateTime.now(), level, msg));
    if (s.logs.length > 2000) s.logs.removeAt(0); // buffer circular (rules)
  }

  void _tick() {
    var running = 0;
    for (final s in scripts) {
      if (s.status != RunStatus.running) {
        continue;
      }
      running++;
      s._tick++;
      s.uptime += const Duration(seconds: 1);
      s.cpuSeconds += 0.05 + _rnd.nextDouble() * 0.1;
      s.ramMb =
          (s.ramMb +
                  (s.baseRam - s.ramMb) * 0.2 +
                  (_rnd.nextDouble() - 0.5) * 2)
              .clamp(4, 999);
      s.ramHistory.add(s.ramMb);
      if (s.ramHistory.length > 40) {
        s.ramHistory.removeAt(0);
      }
      if (_useNativeBackend) {
        final startedAt = _scriptStartedAt[s.id];
        if (startedAt != null) {
          s.uptime = DateTime.now().difference(startedAt);
        }
        continue;
      }
      final r = _rnd.nextDouble();
      if (s.id == 'heartbeat') {
        _log(s, 'INFO', 'tick #${s._tick}');
        if (s._tick % 5 == 0) {
          _log(s, 'DATA', '{"count": ${s._tick}, "kv": "ok"}');
        }
        if (r < 0.06) {
          _log(s, 'WARN', 'Latencia de KV alta: ${(80 + r * 900).round()} ms');
        }
        if (r > 0.97) {
          _log(s, 'ERROR', 'Error simulado (modo prueba)');
        }
      } else if (r < 0.4) {
        _log(
          s,
          r < 0.3 ? 'INFO' : 'DATA',
          r < 0.3
              ? 'Leyendo sensor…'
              : '{"temp": ${(21 + r * 10).toStringAsFixed(1)}}',
        );
      }
    }
    final activeApps = apps.where((a) => a.active).length;
    final load = running + activeApps;
    final targetTemp = 33.5 + load * 0.9;
    tempC += (targetTemp - tempC) * 0.05 + (_rnd.nextDouble() - 0.5) * 0.05;
    powerPct = load == 0
        ? 2 + _rnd.nextDouble() * 2
        : load * 9 + _rnd.nextDouble() * 4;
    notifyListeners();
  }

  @override
  void dispose() {
    _timer?.cancel();
    unawaited(_coreEventSub?.cancel() ?? Future<void>.value());
    super.dispose();
  }
}

String _describePlatformError(Object error) {
  if (error is PlatformException) {
    return error.message ?? 'Error de plataforma (${error.code})';
  }
  return error.toString();
}

String _fakeSha(String seed) {
  final r = Random(seed.hashCode);
  return List.generate(64, (_) => '0123456789abcdef'[r.nextInt(16)]).join();
}

/// Instancia global de la demo.
final hub = HubState();
