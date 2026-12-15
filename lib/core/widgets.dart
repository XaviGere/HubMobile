import 'package:flutter/material.dart';

import 'mock_hub.dart';
import 'theme.dart';

Color statusColor(RunStatus s) => switch (s) {
      RunStatus.running => HubColors.ok,
      RunStatus.idle => HubColors.idle,
      RunStatus.crashed => HubColors.err,
    };

String statusLabel(RunStatus s) => switch (s) {
      RunStatus.running => 'RUNNING',
      RunStatus.idle => 'IDLE',
      RunStatus.crashed => 'CRASHED',
    };

String fmtDuration(Duration d) {
  final h = d.inHours, m = d.inMinutes % 60, s = d.inSeconds % 60;
  String two(int n) => n.toString().padLeft(2, '0');
  return h > 0 ? '$h:${two(m)}:${two(s)}' : '${two(m)}:${two(s)}';
}

/// Badge de estado (píldora con color semántico).
class StatusBadge extends StatelessWidget {
  const StatusBadge(this.label, this.color, {super.key, this.icon});
  final String label;
  final Color color;
  final IconData? icon;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
      decoration: BoxDecoration(
        color: color.withValues(alpha: 0.14),
        borderRadius: BorderRadius.circular(99),
        border: Border.all(color: color.withValues(alpha: 0.35)),
      ),
      child: Row(mainAxisSize: MainAxisSize.min, children: [
        if (icon != null) ...[
          Icon(icon, size: 12, color: color),
          const SizedBox(width: 4),
        ],
        Text(label,
            style: TextStyle(
                fontFamily: kMono,
                fontSize: 11,
                fontWeight: FontWeight.w700,
                color: color,
                letterSpacing: 0.3)),
      ]),
    );
  }
}

/// Icono squircle de módulo.
class ModuleIcon extends StatelessWidget {
  const ModuleIcon(this.icon, this.color, {super.key, this.size = 64});
  final IconData icon;
  final Color color;
  final double size;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: size,
      height: size,
      decoration: ShapeDecoration(
        color: color.withValues(alpha: 0.18),
        shape: RoundedSuperellipseBorder(
          borderRadius: BorderRadius.circular(size * 0.32),
          side: BorderSide(color: color.withValues(alpha: 0.35)),
        ),
      ),
      child: Icon(icon, color: color, size: size * 0.48),
    );
  }
}

/// Título de sección.
class SectionTitle extends StatelessWidget {
  const SectionTitle(this.text, {super.key, this.trailing});
  final String text;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.fromLTRB(4, 20, 4, 8),
      child: Row(children: [
        Expanded(
          child: Text(text.toUpperCase(),
              style: TextStyle(
                  fontSize: 12,
                  fontWeight: FontWeight.w700,
                  letterSpacing: 0.8,
                  color: Theme.of(context).colorScheme.onSurfaceVariant)),
        ),
        ?trailing,
      ]),
    );
  }
}

/// Píldora de estado global del header de Apps.
class GlobalStatusPill extends StatelessWidget {
  const GlobalStatusPill({super.key});

  @override
  Widget build(BuildContext context) {
    final cs = Theme.of(context).colorScheme;
    return ListenableBuilder(
      listenable: hub,
      builder: (context, _) {
        final hot = hub.tempC >= hub.globalMaxTemp - 2;
        final c = hot ? HubColors.warn : (hub.serviceActive ? HubColors.ok : HubColors.idle);
        return Container(
          padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
          decoration: BoxDecoration(
            color: cs.surfaceContainer,
            borderRadius: BorderRadius.circular(99),
            border: Border.all(color: cs.outlineVariant),
          ),
          child: Row(mainAxisSize: MainAxisSize.min, children: [
            Icon(Icons.battery_5_bar_rounded, size: 14, color: cs.onSurfaceVariant),
            Text(' ${hub.battery}%  •  ',
                style: const TextStyle(fontFamily: kMono, fontSize: 12)),
            Container(
                width: 7,
                height: 7,
                decoration: BoxDecoration(color: c, shape: BoxShape.circle)),
            Text(' ${hub.serviceActive ? 'Worker' : 'Reposo'} ${hub.tempC.toStringAsFixed(1)}°C',
                style: const TextStyle(fontFamily: kMono, fontSize: 12)),
          ]),
        );
      },
    );
  }
}

/// Sparkline simple para RAM.
class Sparkline extends StatelessWidget {
  const Sparkline(this.values, {super.key, this.color = HubColors.ok});
  final List<double> values;
  final Color color;

  @override
  Widget build(BuildContext context) =>
      CustomPaint(painter: _SparkPainter(values, color), size: const Size(double.infinity, 36));
}

class _SparkPainter extends CustomPainter {
  _SparkPainter(this.v, this.color);
  final List<double> v;
  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    if (v.length < 2) return;
    final mn = v.reduce((a, b) => a < b ? a : b) - 1;
    final mx = v.reduce((a, b) => a > b ? a : b) + 1;
    final path = Path();
    for (var i = 0; i < v.length; i++) {
      final x = size.width * i / (v.length - 1);
      final y = size.height - (v[i] - mn) / (mx - mn) * size.height;
      i == 0 ? path.moveTo(x, y) : path.lineTo(x, y);
    }
    final fill = Path.from(path)
      ..lineTo(size.width, size.height)
      ..lineTo(0, size.height)
      ..close();
    canvas.drawPath(fill, Paint()..color = color.withValues(alpha: 0.12));
    canvas.drawPath(
        path,
        Paint()
          ..color = color
          ..style = PaintingStyle.stroke
          ..strokeWidth = 1.8);
  }

  @override
  bool shouldRepaint(_SparkPainter old) => true;
}

/// Fila "etiqueta: valor" para hojas de detalle.
class KvRow extends StatelessWidget {
  const KvRow(this.k, this.v, {super.key, this.mono = false});
  final String k, v;
  final bool mono;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Row(crossAxisAlignment: CrossAxisAlignment.start, children: [
        SizedBox(
            width: 110,
            child: Text(k,
                style: TextStyle(color: Theme.of(context).colorScheme.onSurfaceVariant))),
        Expanded(
            child: Text(v,
                style: TextStyle(fontFamily: mono ? kMono : null, fontSize: mono ? 12 : 14))),
      ]),
    );
  }
}

/// Bloque de umbrales individuales con "Usar umbral global".
class ThresholdsEditor extends StatefulWidget {
  const ThresholdsEditor(this.t, {super.key, this.showRam = true, this.onChanged});
  final Thresholds t;
  final bool showRam;
  final void Function()? onChanged;

  @override
  State<ThresholdsEditor> createState() => _ThresholdsEditorState();
}

class _ThresholdsEditorState extends State<ThresholdsEditor> {
  @override
  Widget build(BuildContext context) {
    final t = widget.t;
    return Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
      SwitchListTile(
        contentPadding: EdgeInsets.zero,
        title: const Text('Usar umbral global'),
        subtitle: Text(
            'Global: ${hub.globalMaxTemp.toStringAsFixed(0)} °C · ${hub.globalPowerRatio.toStringAsFixed(1)}x consumo base'),
        value: t.useGlobal,
        onChanged: (v) {
          setState(() => t.useGlobal = v);
          widget.onChanged?.call();
        },
      ),
      if (!t.useGlobal) ...[
        if (widget.showRam)
          _slider('Límite de RAM', '${t.maxRamMb.round()} MB', t.maxRamMb, 32, 400,
              (v) => t.maxRamMb = v),
        _slider('Temperatura máx. batería', '${t.maxTempC.toStringAsFixed(0)} °C',
            t.maxTempC, 35, 48, (v) => t.maxTempC = v),
        _slider('Consumo máx. sobre base', '${t.maxPowerRatio.toStringAsFixed(1)}x',
            t.maxPowerRatio, 1.2, 5, (v) => t.maxPowerRatio = v),
      ],
    ]);
  }

  Widget _slider(String label, String value, double v, double min, double max,
      void Function(double) set) {
    return Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
      Row(children: [
        Expanded(child: Text(label)),
        Text(value, style: const TextStyle(fontFamily: kMono)),
      ]),
      Slider(
        value: v,
        min: min,
        max: max,
        onChanged: (x) => setState(() => set(x)),
        onChangeEnd: (_) => widget.onChanged?.call(),
      ),
    ]);
  }
}
