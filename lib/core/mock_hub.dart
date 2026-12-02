import 'dart:async';
import 'dart:math';

import 'package:flutter/material.dart';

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
  });
  final String id, name, version, description;
  final IconData icon;
  final Color color;
  final List<String> permissions;
  final double storageMb;
  final double ramWhenActive;
  bool active = false;
  final thresholds = Thresholds();
  String get sha256 => _fakeSha(id);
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
  StorePackage(this.id, this.name, this.type, this.available, this.sizeKb,
      {this.installed});
  final String id, name, type, available; // type: APP | SCRIPT
  final int sizeKb;
  String? installed;
  bool busy = false;
  bool get hasUpdate => installed != null && installed != available;
}

class HubState extends ChangeNotifier {
  HubState() {
    for (final s in scripts.where((s) => s.status == RunStatus.running)) {
      s.ramMb = s.baseRam;
      s.uptime = const Duration(minutes: 12, seconds: 31);
    }
    final crashed = scripts.firstWhere((s) => s.status == RunStatus.crashed);
    _log(crashed, 'ERROR', 'ConnectionError: HTTPSConnectionPool timeout');
    _log(crashed, 'WARN', 'Reintento ${crashed.retries}/3 agotado');
    _timer = Timer.periodic(const Duration(seconds: 1), (_) => _tick());
  }

  final _rnd = Random(7);
  Timer? _timer;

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

  // ---- Umbrales globales (Perfil) ----
  double globalRamLimit = 400;
  double globalMaxTemp = 42;
  String tempAction = 'Alertar';
  double globalPowerRatio = 2.5;
  int graceSeconds = 60;
  void touch() => notifyListeners();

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

  final apps = <MiniApp>[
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
      description: 'Prospección territorial y estado de visitas comerciales.',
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

  final scripts = <HubScript>[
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
      description: 'Lee temperatura y humedad de un ESP32 y publica el promedio.',
      status: RunStatus.idle,
      baseRam: 31,
      env: {'ESP32_HOST': 'esp32-patio.local', 'MQTT_TOKEN': 'sk-live-91ab'},
      permissions: ['mqtt', 'kv_storage'],
    ),
    HubScript(
      id: 'scraper_precios',
      name: 'Scraper Precios',
      description: 'Descarga listas de precios de proveedores y detecta cambios.',
      status: RunStatus.crashed,
      retries: 3,
      baseRam: 58,
      env: {'PROVIDER_URL': 'https://proveedor.example', 'API_KEY': 'abc123secret'},
      permissions: ['kv_storage', 'notifications'],
    ),
  ];

  final packages = <StorePackage>[
    StorePackage('panel_prueba', 'Panel de prueba', 'APP', '0.1.0', 84, installed: '0.1.0'),
    StorePackage('mapa_comercios', 'Mapa Comercios', 'APP', '1.3.0', 1840, installed: '1.2.0'),
    StorePackage('notas', 'Notas', 'APP', '0.3.2', 120, installed: '0.3.2'),
    StorePackage('control_esp32', 'Control ESP32', 'APP', '0.2.0', 210, installed: '0.2.0'),
    StorePackage('calc_consumo', 'Calculadora de Consumo', 'APP', '1.0.0', 96),
    StorePackage('heartbeat', 'Heartbeat', 'SCRIPT', '0.1.0', 4, installed: '0.1.0'),
    StorePackage('sensor_poller', 'Sensor Poller', 'SCRIPT', '0.4.0', 9, installed: '0.4.0'),
    StorePackage('scraper_precios', 'Scraper Precios', 'SCRIPT', '1.1.0', 14, installed: '1.0.2'),
    StorePackage('backup_kv', 'Backup KV Nocturno', 'SCRIPT', '0.9.0', 6),
  ];

  // ---- Acciones de scripts ----
  void start(HubScript s) {
    if (s.status == RunStatus.running) return;
    s.status = RunStatus.running;
    s.uptime = Duration.zero;
    s.retries = 0;
    s.ramMb = s.baseRam * 0.6;
    _log(s, 'INFO', 'Proceso iniciado (pid ${1000 + _rnd.nextInt(8999)})');
    notifyListeners();
  }

  void stop(HubScript s) {
    if (s.status != RunStatus.running) return;
    s.status = RunStatus.idle;
    s.ramMb = 0;
    _log(s, 'INFO', 'hub.is_cancelled() → True. Detenido limpiamente.');
    notifyListeners();
  }

  void restart(HubScript s) {
    stop(s);
    s.restarts++;
    start(s);
  }

  void killAll() {
    for (final s in scripts.where((s) => s.status == RunStatus.running)) {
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

  Future<void> install(StorePackage p) async {
    p.busy = true;
    notifyListeners();
    await Future<void>.delayed(const Duration(milliseconds: 1200));
    p.installed = p.available;
    p.busy = false;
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
      if (s.status != RunStatus.running) continue;
      running++;
      s._tick++;
      s.uptime += const Duration(seconds: 1);
      s.cpuSeconds += 0.05 + _rnd.nextDouble() * 0.1;
      s.ramMb = (s.ramMb + (s.baseRam - s.ramMb) * 0.2 + (_rnd.nextDouble() - 0.5) * 2)
          .clamp(4, 999);
      s.ramHistory.add(s.ramMb);
      if (s.ramHistory.length > 40) s.ramHistory.removeAt(0);
      final r = _rnd.nextDouble();
      if (s.id == 'heartbeat') {
        _log(s, 'INFO', 'tick #${s._tick}');
        if (s._tick % 5 == 0) _log(s, 'DATA', '{"count": ${s._tick}, "kv": "ok"}');
        if (r < 0.06) _log(s, 'WARN', 'Latencia de KV alta: ${(80 + r * 900).round()} ms');
        if (r > 0.97) _log(s, 'ERROR', 'Error simulado (modo prueba)');
      } else if (r < 0.4) {
        _log(s, r < 0.3 ? 'INFO' : 'DATA',
            r < 0.3 ? 'Leyendo sensor…' : '{"temp": ${(21 + r * 10).toStringAsFixed(1)}}');
      }
    }
    final activeApps = apps.where((a) => a.active).length;
    final load = running + activeApps;
    final targetTemp = 33.5 + load * 0.9;
    tempC += (targetTemp - tempC) * 0.05 + (_rnd.nextDouble() - 0.5) * 0.05;
    powerPct = load == 0 ? 2 + _rnd.nextDouble() * 2 : load * 9 + _rnd.nextDouble() * 4;
    notifyListeners();
  }

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }
}

String _fakeSha(String seed) {
  final r = Random(seed.hashCode);
  return List.generate(64, (_) => '0123456789abcdef'[r.nextInt(16)]).join();
}

/// Instancia global de la demo.
final hub = HubState();
