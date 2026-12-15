import 'dart:async';

import 'package:flutter/material.dart';

import '../../core/mock_hub.dart';
import '../../core/theme.dart';
import '../../core/widgets.dart';

/// UI-SPEC §3.5 — Configuración global del Hub.
/// Fase 1: MCP y MQTT se muestran deshabilitados ("Próximamente").
class ProfileScreen extends StatelessWidget {
  const ProfileScreen({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Perfil')),
      body: ListenableBuilder(
        listenable: hub,
        builder: (context, _) => ListView(
          padding: const EdgeInsets.fromLTRB(16, 0, 16, 32),
          children: const [
            SectionTitle('Actualizaciones del Hub'),
            _HubUpdateCard(),
            SectionTitle('Servidor MCP (Conexión con IA)', trailing: _Soon()),
            _McpCard(),
            SectionTitle(
              'Conexión MQTT global (ESP32 / IoT)',
              trailing: _Soon(),
            ),
            _MqttCard(),
            SectionTitle('Umbrales globales de seguridad'),
            _ThresholdsCard(),
            SectionTitle('Apariencia y almacenamiento'),
            _AppearanceCard(),
          ],
        ),
      ),
    );
  }
}

class _Soon extends StatelessWidget {
  const _Soon();
  @override
  Widget build(BuildContext context) =>
      const StatusBadge('PRÓXIMAMENTE', HubColors.idle);
}

class _HubUpdateCard extends StatelessWidget {
  const _HubUpdateCard();

  String _mb(int bytes) => (bytes / 1024 / 1024).toStringAsFixed(1);

  @override
  Widget build(BuildContext context) {
    final info = hub.hubUpdate;
    final state = hub.hubUpdateInstallState;
    final message = hub.hubUpdateMessage;
    final progress = hub.hubUpdateProgress;

    return Card(
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            KvRow(
              'Build instalado',
              info?.currentBuild.toString() ?? '—',
              mono: true,
            ),
            if (info != null) ...[
              KvRow('Último build', '${info.latestBuild}', mono: true),
              if (info.publishedAt.isNotEmpty)
                KvRow('Publicado', info.publishedAt, mono: true),
            ],
            const SizedBox(height: 8),
            if (info == null)
              Text(
                hub.usesNativeBackend
                    ? 'Todavía no se comprobó si hay una versión nueva.'
                    : 'Disponible sólo en Android con el core nativo.',
                style: TextStyle(
                  color: Theme.of(context).colorScheme.onSurfaceVariant,
                ),
              )
            else
              Text(
                info.available
                    ? 'Hay una versión nueva del Hub.'
                    : 'Estás usando la última versión publicada.',
                style: TextStyle(
                  color: info.available ? HubColors.warn : HubColors.ok,
                  fontWeight: FontWeight.w600,
                ),
              ),
            if (hub.downloadingHubUpdate) ...[
              const SizedBox(height: 12),
              LinearProgressIndicator(value: progress),
              const SizedBox(height: 6),
              Text(
                progress == null
                    ? 'Descargando actualización…'
                    : 'Descargando ${(progress * 100).round()}%',
                style: const TextStyle(fontFamily: kMono, fontSize: 12),
              ),
            ] else if (message != null && message.isNotEmpty) ...[
              const SizedBox(height: 8),
              Text(
                message,
                style: TextStyle(
                  color: switch (state) {
                    'installed' || 'no_update' => HubColors.ok,
                    'installing' || 'unknown_sources_required' => Theme.of(
                      context,
                    ).colorScheme.onSurface,
                    _ => HubColors.err,
                  },
                ),
              ),
            ],
            const SizedBox(height: 12),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                OutlinedButton.icon(
                  onPressed: !hub.usesNativeBackend || hub.checkingHubUpdate
                      ? null
                      : () => unawaited(hub.checkHubUpdate()),
                  icon: const Icon(Icons.refresh),
                  label: Text(
                    hub.checkingHubUpdate
                        ? 'Buscando…'
                        : 'Buscar actualización',
                  ),
                ),
                if (info?.available == true)
                  FilledButton.icon(
                    onPressed: hub.downloadingHubUpdate
                        ? null
                        : () => unawaited(hub.downloadAndInstallHubUpdate()),
                    icon: const Icon(Icons.system_update_alt),
                    label: Text(
                      hub.downloadingHubUpdate
                          ? 'Descargando…'
                          : 'Descargar e instalar (${_mb(info!.sizeBytes)} MB)',
                    ),
                  ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

class _McpCard extends StatelessWidget {
  const _McpCard();

  @override
  Widget build(BuildContext context) {
    return Card(
      child: Opacity(
        opacity: 0.5,
        child: Column(
          children: [
            const SwitchListTile(
              title: Text('Servidor MCP activo'),
              subtitle: Text(
                '192.168.1.45:3001/mcp',
                style: TextStyle(fontFamily: kMono),
              ),
              value: false,
              onChanged: null,
            ),
            ListTile(
              title: const Text('Bearer Token'),
              subtitle: const Text(
                'hub_••••••••••••',
                style: TextStyle(fontFamily: kMono),
              ),
              trailing: Row(
                mainAxisSize: MainAxisSize.min,
                children: const [
                  IconButton(onPressed: null, icon: Icon(Icons.copy)),
                  IconButton(onPressed: null, icon: Icon(Icons.autorenew)),
                ],
              ),
            ),
            const SwitchListTile(
              title: Text('Puente MCP sobre MQTT'),
              subtitle: Text('Operar el Hub fuera de la red local'),
              value: false,
              onChanged: null,
            ),
            const Divider(height: 1),
            const SwitchListTile(
              title: Text('IA: ejecutar scripts'),
              value: false,
              onChanged: null,
            ),
            const SwitchListTile(
              title: Text('IA: leer KV'),
              value: false,
              onChanged: null,
            ),
            const SwitchListTile(
              title: Text('IA: publicar MQTT'),
              value: false,
              onChanged: null,
            ),
          ],
        ),
      ),
    );
  }
}

class _MqttCard extends StatelessWidget {
  const _MqttCard();

  @override
  Widget build(BuildContext context) {
    Widget field(String label, String hint) => Padding(
      padding: const EdgeInsets.only(bottom: 10),
      child: TextField(
        enabled: false,
        decoration: InputDecoration(
          labelText: label,
          hintText: hint,
          border: const OutlineInputBorder(),
          isDense: true,
        ),
      ),
    );
    return Card(
      child: Opacity(
        opacity: 0.5,
        child: Padding(
          padding: const EdgeInsets.all(14),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Row(
                children: [StatusBadge('DESCONECTADO', HubColors.idle)],
              ),
              const SizedBox(height: 12),
              field('Host', 'broker.example.com'),
              Row(
                children: [
                  Expanded(child: field('Puerto', '8883')),
                  const SizedBox(width: 10),
                  const Expanded(
                    child: SwitchListTile(
                      contentPadding: EdgeInsets.zero,
                      title: Text('TLS'),
                      value: true,
                      onChanged: null,
                    ),
                  ),
                ],
              ),
              field('Usuario', ''),
              field('Contraseña', ''),
              field('Client ID', 'hub-7f3a91'),
            ],
          ),
        ),
      ),
    );
  }
}

class _ThresholdsCard extends StatelessWidget {
  const _ThresholdsCard();

  Future<void> _calibrate(BuildContext context) async {
    final messenger = ScaffoldMessenger.of(context);
    final error = await hub.calibrateBaseline();
    if (error != null) {
      messenger.showSnackBar(SnackBar(content: Text(error)));
    } else {
      messenger.showSnackBar(
        const SnackBar(
          content: Text(
            'Calibrando línea base en reposo durante ~30 s. No inicies módulos.',
          ),
        ),
      );
    }
  }

  Future<void> _confirmShutdown(BuildContext context) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('¿Apagar el Hub?'),
        content: const Text(
          'Se detendrán todos los scripts, se cerrarán las mini-apps abiertas '
          'y el servicio en segundo plano se apagará. El Hub se reactiva al '
          'volver a abrir la app o al iniciar un módulo.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(context).pop(false),
            child: const Text('Cancelar'),
          ),
          FilledButton(
            style: FilledButton.styleFrom(backgroundColor: HubColors.err),
            onPressed: () => Navigator.of(context).pop(true),
            child: const Text('Apagar Hub'),
          ),
        ],
      ),
    );
    if (confirmed == true) {
      await hub.shutdownHub();
      if (context.mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('Hub apagado')),
        );
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    Widget slider(
      String label,
      String value,
      double v,
      double min,
      double max,
      void Function(double) set,
    ) => Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            Expanded(child: Text(label)),
            Text(value, style: const TextStyle(fontFamily: kMono)),
          ],
        ),
        Slider(
          value: v,
          min: min,
          max: max,
          onChanged: (x) {
            set(x);
            hub.touch();
          },
          onChangeEnd: (_) => unawaited(hub.persistWatchdogSettings()),
        ),
      ],
    );

    return Card(
      child: Padding(
        padding: const EdgeInsets.fromLTRB(14, 14, 14, 6),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('Mantener Hub activo en segundo plano'),
              subtitle: const Text(
                'Sólo hace falta para MQTT/MCP o automatizaciones; apagado ahorra batería',
              ),
              value: hub.keepAliveEnabled,
              onChanged: (v) => unawaited(hub.setKeepAlive(v)),
            ),
            const SizedBox(height: 4),
            OutlinedButton.icon(
              onPressed: () => unawaited(_confirmShutdown(context)),
              icon: const Icon(Icons.power_settings_new, color: HubColors.err),
              label: const Text(
                'Apagar Hub',
                style: TextStyle(color: HubColors.err),
              ),
            ),
            const SizedBox(height: 14),
            slider(
              'Techo de RAM (:python_worker)',
              '${hub.globalRamLimit.round()} MB',
              hub.globalRamLimit,
              128,
              1024,
              (v) => hub.globalRamLimit = v,
            ),
            slider(
              'Temperatura máx. batería',
              '${hub.globalMaxTemp.toStringAsFixed(0)} °C',
              hub.globalMaxTemp,
              36,
              48,
              (v) => hub.globalMaxTemp = v,
            ),
            const Text('Acción automática al superarla'),
            const SizedBox(height: 6),
            SegmentedButton<String>(
              segments: const [
                ButtonSegment(value: 'Alertar', label: Text('Alertar')),
                ButtonSegment(
                  value: 'Reducir prioridad',
                  label: Text('Reducir'),
                ),
                ButtonSegment(
                  value: 'Pausar no críticos',
                  label: Text('Pausar'),
                ),
              ],
              selected: {hub.tempAction},
              onSelectionChanged: (v) {
                hub.tempAction = v.first;
                hub.touch();
                unawaited(hub.persistWatchdogSettings());
              },
            ),
            const SizedBox(height: 14),
            slider(
              'Consumo anormal (sostenido ${hub.graceSeconds}s)',
              '> ${hub.globalPowerRatio.toStringAsFixed(1)}x base',
              hub.globalPowerRatio,
              1.2,
              5,
              (v) => hub.globalPowerRatio = v,
            ),
            if (hub.baselineMa > 0)
              Padding(
                padding: const EdgeInsets.only(bottom: 8),
                child: Text(
                  'Línea base: ${hub.baselineMa.toStringAsFixed(0)} mA en reposo',
                  style: const TextStyle(fontFamily: kMono, fontSize: 12),
                ),
              ),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                OutlinedButton.icon(
                  onPressed: hub.calibratingBaseline
                      ? null
                      : () => unawaited(_calibrate(context)),
                  icon: const Icon(Icons.tune),
                  label: Text(
                    hub.calibratingBaseline
                        ? 'Calibrando… (~30 s)'
                        : 'Calibrar línea base',
                  ),
                ),
                const _DozeExemptionButton(),
              ],
            ),
            const SizedBox(height: 8),
          ],
        ),
      ),
    );
  }
}

class _AppearanceCard extends StatelessWidget {
  const _AppearanceCard();

  @override
  Widget build(BuildContext context) {
    final total = hub.apps.fold(0.0, (a, x) => a + x.storageMb) + 3.6;
    final logLines = hub.scripts.fold(0, (a, s) => a + s.logs.length);
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text('Tema'),
            const SizedBox(height: 6),
            SizedBox(
              width: double.infinity,
              child: SegmentedButton<ThemeMode>(
                segments: const [
                  ButtonSegment(value: ThemeMode.dark, label: Text('Oscuro')),
                  ButtonSegment(value: ThemeMode.light, label: Text('Claro')),
                  ButtonSegment(
                    value: ThemeMode.system,
                    label: Text('Sistema'),
                  ),
                ],
                selected: {hub.themeMode},
                onSelectionChanged: (v) => hub.setTheme(v.first),
              ),
            ),
            const SizedBox(height: 16),
            KvRow('Módulos', '${total.toStringAsFixed(1)} MB', mono: true),
            KvRow('Logs en memoria', '$logLines líneas', mono: true),
            const SizedBox(height: 8),
            OutlinedButton.icon(
              onPressed: hub.clearLogs,
              icon: const Icon(Icons.delete_sweep_outlined),
              label: const Text('Limpiar logs antiguos'),
            ),
          ],
        ),
      ),
    );
  }
}

/// Botón de exención de optimización de batería: muestra el estado real
/// (PowerManager.isIgnoringBatteryOptimizations) y abre los ajustes del
/// sistema (ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).
class _DozeExemptionButton extends StatefulWidget {
  const _DozeExemptionButton();

  @override
  State<_DozeExemptionButton> createState() => _DozeExemptionButtonState();
}

class _DozeExemptionButtonState extends State<_DozeExemptionButton> {
  bool? _exempt;

  @override
  void initState() {
    super.initState();
    _refresh();
  }

  Future<void> _refresh() async {
    final exempt = await hub.isIgnoringBatteryOptimizations();
    if (mounted) setState(() => _exempt = exempt);
  }

  Future<void> _openSettings() async {
    final opened = await hub.openBatteryOptimizationSettings();
    if (!mounted) return;
    if (!opened) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('No se pudieron abrir los ajustes')),
      );
      return;
    }
    // Al volver de los ajustes, relee el estado real.
    unawaited(Future<void>.delayed(const Duration(seconds: 1), _refresh));
  }

  @override
  Widget build(BuildContext context) {
    final exempt = _exempt;
    return OutlinedButton.icon(
      onPressed: hub.usesNativeBackend ? () => unawaited(_openSettings()) : null,
      icon: Icon(
        exempt == true
            ? Icons.battery_saver
            : Icons.battery_saver_outlined,
      ),
      label: Text(
        exempt == null
            ? 'Exención Doze'
            : exempt
                ? 'Doze: exenta'
                : 'Doze: optimizada',
      ),
    );
  }
}
