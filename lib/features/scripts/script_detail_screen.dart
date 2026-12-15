import 'dart:async';

import 'package:flutter/material.dart';

import '../../core/mock_hub.dart';
import '../../core/theme.dart';
import '../../core/widgets.dart';

/// UI-SPEC §3.3 — Detalle de Script con 3 sub-pestañas.
class ScriptDetailScreen extends StatefulWidget {
  const ScriptDetailScreen(this.s, {super.key, this.initialTab = 0});
  final HubScript s;
  final int initialTab; // 0 Consola, 1 Telemetría, 2 Config

  @override
  State<ScriptDetailScreen> createState() => _ScriptDetailScreenState();
}

class _ScriptDetailScreenState extends State<ScriptDetailScreen> {
  late int _tab = widget.initialTab;

  @override
  void initState() {
    super.initState();
    // Carga la config de ejecución persistida en el proceso principal.
    hub.loadScriptConfig(widget.s);
  }

  @override
  Widget build(BuildContext context) {
    final s = widget.s;
    return ListenableBuilder(
      listenable: hub,
      builder: (context, _) {
        final running = s.status == RunStatus.running;
        return Scaffold(
          appBar: AppBar(
            title: Text(s.name, style: const TextStyle(fontSize: 18)),
            actions: [
              StatusBadge(statusLabel(s.status), statusColor(s.status)),
              const SizedBox(width: 16),
            ],
          ),
          body: Column(children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 4, 16, 12),
              child: SizedBox(
                width: double.infinity,
                child: SegmentedButton<int>(
                  showSelectedIcon: false,
                  segments: const [
                    ButtonSegment(value: 0, label: Text('Consola')),
                    ButtonSegment(value: 1, label: Text('Telemetría')),
                    ButtonSegment(value: 2, label: Text('Config')),
                  ],
                  selected: {_tab},
                  onSelectionChanged: (v) => setState(() => _tab = v.first),
                ),
              ),
            ),
            Expanded(
              child: switch (_tab) {
                0 => _Console(s),
                1 => _Telemetry(s),
                _ => _Config(s),
              },
            ),
          ]),
          bottomNavigationBar: SafeArea(
            child: Container(
              padding: const EdgeInsets.fromLTRB(16, 10, 16, 10),
              decoration: BoxDecoration(
                border: Border(top: BorderSide(color: Theme.of(context).colorScheme.outlineVariant)),
              ),
              child: Row(children: [
                Expanded(
                  child: FilledButton.icon(
                    style: FilledButton.styleFrom(
                      padding: _btnPad,
                      backgroundColor: running ? HubColors.err : null,
                      foregroundColor: running ? Colors.white : null,
                    ),
                    onPressed: () => running ? hub.stop(s) : hub.start(s),
                    icon: Icon(running ? Icons.stop_rounded : Icons.play_arrow_rounded),
                    label: _fit(running ? 'Detener' : 'Iniciar'),
                  ),
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: OutlinedButton.icon(
                    style: OutlinedButton.styleFrom(padding: _btnPad),
                    onPressed: () => hub.restart(s),
                    icon: const Icon(Icons.restart_alt),
                    label: _fit('Reiniciar'),
                  ),
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: OutlinedButton.icon(
                    style: OutlinedButton.styleFrom(padding: _btnPad),
                    onPressed: () => unawaited(_exportLogs(context, s)),
                    icon: const Icon(Icons.ios_share),
                    label: _fit('Exportar Log'),
                  ),
                ),
              ]),
            ),
          ),
        );
      },
    );
  }
}

const _btnPad = EdgeInsets.symmetric(horizontal: 8);

Widget _fit(String t) => FittedBox(fit: BoxFit.scaleDown, child: Text(t, maxLines: 1));

// ---------------- Consola ----------------
class _Console extends StatefulWidget {
  const _Console(this.s);
  final HubScript s;

  @override
  State<_Console> createState() => _ConsoleState();
}

class _ConsoleState extends State<_Console> {
  String _filter = 'ALL';
  bool _autoScroll = true;
  final _scroll = ScrollController();

  static const _levels = {'ALL': null, 'INFO': 'INFO', 'WARN': 'WARN', 'ERR': 'ERROR', 'DATA': 'DATA'};

  Color _levelColor(String l) => switch (l) {
        'WARN' => HubColors.warn,
        'ERROR' => HubColors.err,
        'DATA' => const Color(0xFF38BDF8),
        _ => const Color(0xFFCBD5E1),
      };

  @override
  void dispose() {
    _scroll.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final want = _levels[_filter];
    final lines = want == null ? widget.s.logs : widget.s.logs.where((l) => l.level == want).toList();

    if (_autoScroll) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (_scroll.hasClients) _scroll.jumpTo(_scroll.position.maxScrollExtent);
      });
    }

    return Column(children: [
      SingleChildScrollView(
        scrollDirection: Axis.horizontal,
        padding: const EdgeInsets.symmetric(horizontal: 16),
        child: Row(children: [
          for (final f in _levels.keys) ...[
            ChoiceChip(
              label: Text(f, style: const TextStyle(fontFamily: kMono, fontSize: 12)),
              selected: _filter == f,
              onSelected: (_) => setState(() => _filter = f),
            ),
            const SizedBox(width: 6),
          ],
          const SizedBox(width: 6),
          const Text('Auto-scroll'),
          Switch(value: _autoScroll, onChanged: (v) => setState(() => _autoScroll = v)),
        ]),
      ),
      const SizedBox(height: 8),
      Expanded(
        child: Container(
          margin: const EdgeInsets.fromLTRB(16, 0, 16, 12),
          decoration: BoxDecoration(
            color: Colors.black,
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: HubColors.border),
          ),
          child: lines.isEmpty
              ? const Center(
                  child: Text('Sin salida todavía.',
                      style: TextStyle(fontFamily: kMono, color: HubColors.idle)))
              : ListView.builder(
                  controller: _scroll,
                  padding: const EdgeInsets.all(10),
                  itemCount: lines.length,
                  itemBuilder: (context, i) {
                    final l = lines[i];
                    final t = l.time;
                    String two(int n) => n.toString().padLeft(2, '0');
                    return Text.rich(
                      TextSpan(children: [
                        TextSpan(
                            text: '${two(t.hour)}:${two(t.minute)}:${two(t.second)} ',
                            style: const TextStyle(color: HubColors.idle)),
                        TextSpan(
                            text: '${l.level.padRight(5)} ',
                            style: TextStyle(color: _levelColor(l.level), fontWeight: FontWeight.w700)),
                        TextSpan(text: l.msg, style: TextStyle(color: _levelColor(l.level))),
                      ]),
                      style: const TextStyle(fontFamily: kMono, fontSize: 12, height: 1.45),
                    );
                  },
                ),
        ),
      ),
    ]);
  }
}

// ---------------- Telemetría ----------------
class _Telemetry extends StatelessWidget {
  const _Telemetry(this.s);
  final HubScript s;

  bool _sensitive(String k) =>
      RegExp('KEY|TOKEN|SECRET|PASS', caseSensitive: false).hasMatch(k);

  @override
  Widget build(BuildContext context) {
    final running = s.status == RunStatus.running;
    final share = hub.ramUsed == 0 ? 0 : s.ramMb / hub.ramUsed;
    return ListView(padding: const EdgeInsets.fromLTRB(16, 0, 16, 24), children: [
      Card(
        child: Padding(
          padding: const EdgeInsets.all(14),
          child: Text(s.description),
        ),
      ),
      const SizedBox(height: 10),
      GridView.count(
        crossAxisCount: 2,
        shrinkWrap: true,
        physics: const NeverScrollableScrollPhysics(),
        mainAxisSpacing: 10,
        crossAxisSpacing: 10,
        childAspectRatio: 1.35,
        children: [
          _MetricCard(
            'RAM usada',
            running ? '${s.ramMb.round()} MB' : '—',
            footer: Sparkline(s.ramHistory),
          ),
          _MetricCard(
            'Temp. / Consumo',
            '${hub.tempC.toStringAsFixed(1)} °C',
            sub: running ? '+${(hub.powerPct * share).round()}% sobre consumo base' : 'Sin carga',
          ),
          _MetricCard('Hilos activos', running ? '${s.threads}' : '0',
              sub: s.exclusive ? 'Exclusivo' : 'ThreadPool'),
          _MetricCard('Reinicios', '${s.restarts}', sub: 'Reintentos: ${s.retries}/${s.maxRetries}'),
        ],
      ),
      const SectionTitle('Variables de entorno (ENV)'),
      Card(
        child: Column(children: [
          for (final e in s.env.entries)
            ListTile(
              dense: true,
              title: Text(e.key, style: const TextStyle(fontFamily: kMono)),
              trailing: Text(_sensitive(e.key) ? '••••••••' : e.value,
                  style: const TextStyle(fontFamily: kMono, color: HubColors.idle)),
            ),
        ]),
      ),
      const SectionTitle('Permisos concedidos'),
      Wrap(spacing: 8, runSpacing: 8, children: [
        for (final p in s.permissions) Chip(label: Text(p, style: const TextStyle(fontFamily: kMono))),
      ]),
    ]);
  }
}

class _MetricCard extends StatelessWidget {
  const _MetricCard(this.label, this.value, {this.sub, this.footer});
  final String label, value;
  final String? sub;
  final Widget? footer;

  @override
  Widget build(BuildContext context) {
    final cs = Theme.of(context).colorScheme;
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          Text(label, style: TextStyle(fontSize: 12, color: cs.onSurfaceVariant)),
          const SizedBox(height: 4),
          Text(value,
              style: const TextStyle(fontFamily: kMono, fontSize: 20, fontWeight: FontWeight.w700)),
          const Spacer(),
          ?footer,
          if (sub != null)
            Text(sub!, style: TextStyle(fontSize: 11, color: cs.onSurfaceVariant)),
        ]),
      ),
    );
  }
}

// ---------------- Config ----------------
class _Config extends StatefulWidget {
  const _Config(this.s);
  final HubScript s;

  @override
  State<_Config> createState() => _ConfigState();
}

class _ConfigState extends State<_Config> {
  /// Aplica el cambio y lo persiste en el proceso principal (ARCHITECTURE §2).
  void _apply(void Function() change) {
    setState(change);
    hub.persistScriptConfig(widget.s);
  }

  @override
  Widget build(BuildContext context) {
    final s = widget.s;
    return ListView(padding: const EdgeInsets.fromLTRB(16, 0, 16, 24), children: [
      const SectionTitle('Modo de ejecución'),
      SegmentedButton<bool>(
        segments: const [
          ButtonSegment(value: false, label: Text('Concurrente')),
          ButtonSegment(value: true, label: Text('Exclusivo')),
        ],
        selected: {s.exclusive},
        onSelectionChanged: (v) => _apply(() => s.exclusive = v.first),
      ),
      const SectionTitle('Política de reinicio'),
      SegmentedButton<String>(
        segments: const [
          ButtonSegment(value: 'no', label: Text('no')),
          ButtonSegment(value: 'on-failure', label: Text('on-failure')),
          ButtonSegment(value: 'always', label: Text('always')),
        ],
        selected: {s.restartPolicy},
        onSelectionChanged: (v) => _apply(() => s.restartPolicy = v.first),
      ),
      const SizedBox(height: 8),
      Row(children: [
        const Expanded(child: Text('Máximo de reintentos')),
        IconButton(
            onPressed: s.maxRetries > 0 ? () => _apply(() => s.maxRetries--) : null,
            icon: const Icon(Icons.remove)),
        Text('${s.maxRetries}', style: const TextStyle(fontFamily: kMono, fontSize: 16)),
        IconButton(
            onPressed: () => _apply(() => s.maxRetries++), icon: const Icon(Icons.add)),
      ]),
      const SectionTitle('Energía'),
      SwitchListTile(
        contentPadding: EdgeInsets.zero,
        title: const Text('WakeLock'),
        subtitle: const Text('Mantener la CPU despierta con la pantalla apagada'),
        value: s.wakeLock,
        onChanged: (v) => _apply(() => s.wakeLock = v),
      ),
      const SizedBox(height: 4),
      const Text('Prioridad de hilo'),
      const SizedBox(height: 6),
      SegmentedButton<bool>(
        segments: const [
          ButtonSegment(value: true, label: Text('Background')),
          ButtonSegment(value: false, label: Text('Default')),
        ],
        selected: {s.backgroundPriority},
        onSelectionChanged: (v) => _apply(() => s.backgroundPriority = v.first),
      ),
      const SectionTitle('Umbrales individuales'),
      ThresholdsEditor(s.thresholds, onChanged: () => hub.persistScriptConfig(s)),
    ]);
  }
}

/// Exporta el log como archivo .log en cacheDir/shared_logs/ y abre el
/// share sheet de Android (FileProvider con grant temporal de lectura).
Future<void> _exportLogs(BuildContext context, HubScript s) async {
  final messenger = ScaffoldMessenger.of(context);
  final exported = await hub.exportScriptLogs(s);
  if (hub.usesNativeBackend) {
    if (!exported) {
      messenger.showSnackBar(
        const SnackBar(content: Text('No se pudo exportar el log')),
      );
    }
    // En Android el share sheet ya se abrió: no hace falta snackbar de éxito.
    return;
  }
  messenger.showSnackBar(
    SnackBar(content: Text('${s.logs.length} líneas exportadas (demo)')),
  );
}
