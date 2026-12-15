import 'package:flutter/material.dart';

import '../../core/mock_hub.dart';
import '../../core/theme.dart';
import '../../core/widgets.dart';
import 'script_detail_screen.dart';

/// UI-SPEC §3.2 — Centro de mando y telemetría general.
class ScriptsScreen extends StatelessWidget {
  ScriptsScreen({super.key, HubState? state}) : state = state ?? hub;

  final HubState state;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Scripts')),
      body: ListenableBuilder(
        listenable: state,
        builder: (context, _) => ListView(
          padding: const EdgeInsets.fromLTRB(16, 8, 16, 24),
          children: [
            _TelemetryPanel(state),
            const SectionTitle('Scripts instalados'),
            for (final s in state.scripts) ...[
              _ScriptCard(s, state),
              const SizedBox(height: 10),
            ],
          ],
        ),
      ),
    );
  }
}

class _TelemetryPanel extends StatefulWidget {
  const _TelemetryPanel(this.state);

  final HubState state;

  @override
  State<_TelemetryPanel> createState() => _TelemetryPanelState();
}

class _TelemetryPanelState extends State<_TelemetryPanel> {
  bool _expanded = false;

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: widget.state,
      builder: (context, _) {
        final state = widget.state;
        final cs = Theme.of(context).colorScheme;
        final active = state.usesNativeBackend
            ? (state.nativeServiceActive || state.serviceActive)
            : state.serviceActive;
        final ramUsed = state.displayRamUsed;
        final powerPct = state.displayPowerPct;
        final ramPct = ramUsed / state.globalRamLimit;
        final tempColor = state.tempC >= state.globalMaxTemp
            ? HubColors.err
            : state.tempC >= state.globalMaxTemp - 3
                ? HubColors.warn
                : cs.onSurface;

        return Card(
          clipBehavior: Clip.antiAlias,
          child: InkWell(
            onTap: () => setState(() => _expanded = !_expanded),
            child: Padding(
              padding: const EdgeInsets.all(14),
              child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                Row(children: [
                  StatusBadge(active ? 'SERVICIO ACTIVO' : 'DETENIDO',
                      active ? HubColors.ok : HubColors.idle),
                  const Spacer(),
                  FilledButton.icon(
                    style: FilledButton.styleFrom(
                      backgroundColor: HubColors.err,
                      foregroundColor: Colors.white,
                      visualDensity: VisualDensity.compact,
                    ),
                    onPressed: active ? state.killAll : null,
                    icon: const Icon(Icons.dangerous_outlined, size: 18),
                    label: const Text('Kill All'),
                  ),
                ]),
                const SizedBox(height: 12),
                Row(children: [
                  _metric('RAM', '${ramUsed.round()} / ${state.globalRamLimit.round()} MB',
                      ramPct > 0.85 ? HubColors.warn : cs.onSurface),
                  _metric('Batería', '${state.tempC.toStringAsFixed(1)} °C', tempColor),
                  _metric('Consumo', '${powerPct >= 0 ? '+' : ''}${powerPct.round()}% s/ base',
                      powerPct > 100 ? HubColors.warn : cs.onSurface),
                ]),
                const SizedBox(height: 8),
                ClipRRect(
                  borderRadius: BorderRadius.circular(4),
                  child: LinearProgressIndicator(
                    value: ramPct.clamp(0, 1),
                    minHeight: 4,
                    backgroundColor: cs.surfaceContainerHigh,
                    color: ramPct > 0.85 ? HubColors.warn : HubColors.ok,
                  ),
                ),
                AnimatedCrossFade(
                  duration: const Duration(milliseconds: 200),
                  crossFadeState: _expanded ? CrossFadeState.showSecond : CrossFadeState.showFirst,
                  firstChild: Center(
                    child: Icon(Icons.expand_more, size: 20, color: cs.onSurfaceVariant),
                  ),
                  secondChild: _breakdown(context),
                ),
              ]),
            ),
          ),
        );
      },
    );
  }

  Widget _metric(String label, String value, Color color) => Expanded(
        child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          Text(label,
              style: TextStyle(
                  fontSize: 11, color: Theme.of(context).colorScheme.onSurfaceVariant)),
          const SizedBox(height: 2),
          Text(value,
              style: TextStyle(
                  fontFamily: kMono, fontSize: 13, fontWeight: FontWeight.w600, color: color)),
        ]),
      );

  Widget _breakdown(BuildContext context) {
    final cs = Theme.of(context).colorScheme;
    final rows = <({String name, String kind, double ram, int threads, double cpu, int restarts})>[
      for (final s in widget.state.scripts.where((s) => s.status == RunStatus.running))
        (name: s.name, kind: 'SCRIPT', ram: s.ramMb, threads: s.threads, cpu: s.cpuSeconds, restarts: s.restarts),
      for (final a in widget.state.apps.where((a) => a.active))
        (name: a.name, kind: 'APP', ram: a.ramWhenActive, threads: 1, cpu: 0, restarts: 0),
    ];
    final maxRam = rows.isEmpty ? 1.0 : rows.map((r) => r.ram).reduce((a, b) => a > b ? a : b);
    return Padding(
      padding: const EdgeInsets.only(top: 14),
      child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        Text('Desglose por módulo activo',
            style: TextStyle(fontSize: 12, color: cs.onSurfaceVariant)),
        const SizedBox(height: 8),
        if (rows.isEmpty)
          const Text('Sin módulos activos.')
        else
          for (final r in rows)
            Padding(
              padding: const EdgeInsets.only(bottom: 10),
              child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                Row(children: [
                  Expanded(child: Text(r.name, style: const TextStyle(fontWeight: FontWeight.w600))),
                  Text(r.kind, style: const TextStyle(fontFamily: kMono, fontSize: 11, color: HubColors.idle)),
                ]),
                const SizedBox(height: 4),
                LinearProgressIndicator(
                  value: r.ram / maxRam,
                  minHeight: 6,
                  borderRadius: BorderRadius.circular(3),
                  backgroundColor: cs.surfaceContainerHigh,
                  color: HubColors.ok,
                ),
                const SizedBox(height: 4),
                Text(
                  '${r.ram.round()} MB · ${r.threads} hilo(s) · CPU ${r.cpu.toStringAsFixed(1)} s · ${r.restarts} reinicios · térmico ${(r.ram / maxRam * 100).round()}%',
                  style: const TextStyle(fontFamily: kMono, fontSize: 11),
                ),
              ]),
            ),
        Center(child: Icon(Icons.expand_less, size: 20, color: cs.onSurfaceVariant)),
      ]),
    );
  }
}

class _ScriptCard extends StatelessWidget {
  const _ScriptCard(this.s, this.state);
  final HubScript s;
  final HubState state;

  @override
  Widget build(BuildContext context) {
    final running = s.status == RunStatus.running;
    void open(int tab) => Navigator.of(context)
        .push(MaterialPageRoute(builder: (_) => ScriptDetailScreen(s, initialTab: tab)));

    return Card(
      clipBehavior: Clip.antiAlias,
      child: InkWell(
        onTap: () => open(1),
        child: Padding(
          padding: const EdgeInsets.fromLTRB(14, 12, 6, 12),
          child: Row(children: [
            Expanded(
              child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                Row(children: [
                  StatusBadge(
                    s.status == RunStatus.crashed
                        ? 'CRASHED ×${s.retries}'
                        : statusLabel(s.status),
                    statusColor(s.status),
                  ),
                ]),
                const SizedBox(height: 6),
                Text(s.name, style: const TextStyle(fontSize: 16, fontWeight: FontWeight.w600)),
                const SizedBox(height: 2),
                Text(
                  running
                      ? '⏱ ${fmtDuration(s.uptime)} · ${s.ramMb.round()} MB'
                      : '⏱ --:-- · — MB',
                  style: const TextStyle(fontFamily: kMono, fontSize: 12, color: HubColors.idle),
                ),
              ]),
            ),
            IconButton(
              tooltip: 'Iniciar',
              onPressed: running ? null : () => state.start(s),
              icon: const Icon(Icons.play_arrow_rounded),
              color: HubColors.ok,
            ),
            IconButton(
              tooltip: 'Detener',
              onPressed: running ? () => state.stop(s) : null,
              icon: const Icon(Icons.stop_rounded),
              color: HubColors.err,
            ),
            IconButton(
              tooltip: 'Logs',
              onPressed: () => open(0),
              icon: const Icon(Icons.article_outlined),
            ),
          ]),
        ),
      ),
    );
  }
}
