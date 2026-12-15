import 'dart:async';

import 'package:flutter/material.dart';

import '../../core/mock_hub.dart';
import '../../core/theme.dart';
import '../../core/uninstall_dialog.dart';
import '../../core/widgets.dart';

/// UI-SPEC §3.1 — Launcher limpio de Mini-Apps.
class AppsScreen extends StatelessWidget {
  const AppsScreen({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Modular Hub'),
        actions: const [GlobalStatusPill(), SizedBox(width: 12)],
      ),
      body: ListenableBuilder(
        listenable: hub,
        builder: (context, _) => GridView.builder(
          padding: const EdgeInsets.fromLTRB(16, 16, 16, 24),
          gridDelegate: const SliverGridDelegateWithFixedCrossAxisCount(
            crossAxisCount: 3,
            mainAxisSpacing: 20,
            crossAxisSpacing: 12,
            childAspectRatio: 0.82,
          ),
          itemCount: hub.apps.length,
          itemBuilder: (context, i) => _AppTile(hub.apps[i]),
        ),
      ),
    );
  }
}

class _AppTile extends StatelessWidget {
  const _AppTile(this.app);
  final MiniApp app;

  @override
  Widget build(BuildContext context) {
    return InkWell(
      borderRadius: BorderRadius.circular(16),
      onTap: () {
        if (hub.usesNativeBackend) {
          unawaited(
            hub.openMiniApp(app).then((opened) {
              if (!opened && context.mounted) {
                _demo(context, 'No se pudo abrir ${app.name}');
              }
            }),
          );
          return;
        }
        Navigator.of(context).push(
          MaterialPageRoute(
            fullscreenDialog: true,
            builder: (_) => MiniAppHost(app),
          ),
        );
      },
      onLongPress: () => showAppDetails(context, app),
      child: Column(
        mainAxisAlignment: MainAxisAlignment.center,
        children: [
          ModuleIcon(app.icon, app.color),
          const SizedBox(height: 8),
          Text(
            app.name,
            textAlign: TextAlign.center,
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
            style: const TextStyle(fontSize: 13),
          ),
        ],
      ),
    );
  }
}

/// Long-press: Modal Bottom Sheet de Detalles de Mini-App.
void showAppDetails(BuildContext context, MiniApp app) {
  unawaited(hub.loadAppThresholds(app));
  showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    showDragHandle: true,
    builder: (context) => DraggableScrollableSheet(
      expand: false,
      initialChildSize: 0.75,
      maxChildSize: 0.95,
      builder: (context, scroll) => ListenableBuilder(
        listenable: hub,
        builder: (context, _) => ListView(
          controller: scroll,
          padding: const EdgeInsets.fromLTRB(20, 0, 20, 32),
          children: [
            Row(
              children: [
                ModuleIcon(app.icon, app.color, size: 52),
                const SizedBox(width: 14),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        app.name,
                        style: const TextStyle(
                          fontSize: 20,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                      Text(
                        'v${app.version}',
                        style: const TextStyle(
                          fontFamily: kMono,
                          color: HubColors.idle,
                        ),
                      ),
                    ],
                  ),
                ),
                StatusBadge(
                  app.active ? 'ACTIVA' : 'INSTALLED',
                  app.active ? HubColors.ok : HubColors.idle,
                ),
              ],
            ),
            const SizedBox(height: 12),
            Text(app.description),
            const SectionTitle('Integridad'),
            Row(
              children: [
                const StatusBadge(
                  'SHA256: VERIFICADO',
                  HubColors.ok,
                  icon: Icons.verified,
                ),
              ],
            ),
            const SizedBox(height: 6),
            SelectableText(
              app.sha256,
              style: const TextStyle(
                fontFamily: kMono,
                fontSize: 11,
                color: HubColors.idle,
              ),
            ),
            const SectionTitle('Consumo'),
            if (app.active && hub.usesNativeBackend)
              // El WebView comparte el proceso principal con la UI: no se
              // puede atribuir RAM por mini-app (ARCHITECTURE §1). Se muestra
              // el PSS real total del proceso.
              FutureBuilder<double>(
                future: hub.mainProcessMemoryMb(),
                builder: (context, snap) => KvRow(
                  'RAM',
                  snap.hasData
                      ? '${snap.data!.round()} MB (proceso principal compartido)'
                      : 'midiendo…',
                  mono: true,
                ),
              )
            else
              KvRow(
                'RAM',
                app.active
                    ? '${app.ramWhenActive.round()} MB (WebView activo)'
                    : '— (inactiva)',
                mono: true,
              ),
            KvRow(
              'Almacenamiento',
              '${app.storageMb.toStringAsFixed(1)} MB (SQLite + archivos)',
              mono: true,
            ),
            const SectionTitle('Umbrales de esta Mini-App'),
            ThresholdsEditor(
              app.thresholds,
              showRam: false,
              onChanged: () => hub.persistAppThresholds(app),
            ),
            const SectionTitle('Permisos concedidos'),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                for (final p in app.permissions)
                  Chip(label: Text(_permLabel(p))),
              ],
            ),
            const SectionTitle('Acciones'),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                OutlinedButton.icon(
                  onPressed: () => _clearCache(context, app),
                  icon: const Icon(Icons.cleaning_services_outlined),
                  label: const Text('Limpiar caché'),
                ),
                OutlinedButton.icon(
                  onPressed: () => _clearAppData(context, app),
                  icon: const Icon(Icons.restart_alt),
                  label: const Text('Borrar datos'),
                ),
                FilledButton.icon(
                  style: FilledButton.styleFrom(
                    backgroundColor: HubColors.err,
                    foregroundColor: Colors.white,
                  ),
                  onPressed: () => _uninstallApp(context, app),
                  icon: const Icon(Icons.delete_outline),
                  label: const Text('Desinstalar'),
                ),
              ],
            ),
          ],
        ),
      ),
    ),
  );
}

void _clearCache(BuildContext context, MiniApp app) {
  final messenger = ScaffoldMessenger.of(context);
  unawaited(
    hub.clearModuleCache(app).then((cleared) {
      messenger.showSnackBar(
        SnackBar(
          content: Text(
            cleared
                ? 'Caché limpiada (temporales del módulo y caché del WebView)'
                : 'No se pudo limpiar la caché',
          ),
        ),
      );
    }),
  );
}

void _clearAppData(BuildContext context, MiniApp app) {
  if (!hub.usesNativeBackend) {
    _demo(context, 'Datos borrados (demo)');
    return;
  }
  final messenger = ScaffoldMessenger.of(context);
  unawaited(
    showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        title: Text('Borrar datos de ${app.name}'),
        content: const Text(
          'Se borrará el almacenamiento KV y todos los datos guardados '
          'por la mini-app. Los archivos instalados no se tocan. '
          'Esta acción no se puede deshacer.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(dialogContext).pop(false),
            child: const Text('Cancelar'),
          ),
          FilledButton(
            style: FilledButton.styleFrom(backgroundColor: HubColors.err),
            onPressed: () => Navigator.of(dialogContext).pop(true),
            child: const Text('Borrar datos'),
          ),
        ],
      ),
    ).then((confirmed) async {
      if (confirmed != true) return;
      final cleared = await hub.clearAppData(app);
      messenger.showSnackBar(
        SnackBar(
          content: Text(
            cleared
                ? 'Datos de ${app.name} borrados'
                : 'No se pudieron borrar los datos',
          ),
        ),
      );
    }),
  );
}

void _uninstallApp(BuildContext context, MiniApp app) {
  final messenger = ScaffoldMessenger.of(context);
  unawaited(
    showUninstallPackageDialog(context, app.name).then((confirmation) async {
      if (confirmation == null) return;
      final removed = await hub.uninstallPackage(
        app.id,
        deleteData: confirmation.deleteData,
      );
      if (removed && context.mounted) Navigator.of(context).pop();
      messenger.showSnackBar(
        SnackBar(
          content: Text(
            removed
                ? '${app.name} desinstalada'
                : 'No se pudo desinstalar ${app.name}',
          ),
        ),
      );
    }),
  );
}

String _permLabel(String p) => switch (p) {
  'gps' => 'GPS',
  'kv_storage' => 'Almacenamiento KV',
  'mqtt' => 'MQTT',
  'invoke_scripts' => 'Invocar Scripts',
  'notifications' => 'Notificaciones',
  _ => p,
};

void _demo(BuildContext context, String msg) =>
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(msg)));

/// Tap corto: Mini-App a pantalla completa (placeholder del WebView aislado).
class MiniAppHost extends StatefulWidget {
  const MiniAppHost(this.app, {super.key});
  final MiniApp app;

  @override
  State<MiniAppHost> createState() => _MiniAppHostState();
}

class _MiniAppHostState extends State<MiniAppHost> {
  @override
  void initState() {
    super.initState();
    hub.setAppActive(widget.app, true);
  }

  @override
  void dispose() {
    // Volver al Hub: en la versión real la sesión sigue si la app permite segundo plano.
    hub.setAppActive(widget.app, false);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final app = widget.app;
    return Scaffold(
      appBar: AppBar(
        leading: IconButton(
          tooltip: 'Volver al Hub',
          icon: const Icon(Icons.arrow_back),
          onPressed: () => Navigator.of(context).pop(),
        ),
        title: Text(app.name, style: const TextStyle(fontSize: 18)),
      ),
      body: Center(
        child: Padding(
          padding: const EdgeInsets.all(32),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              ModuleIcon(app.icon, app.color, size: 96),
              const SizedBox(height: 20),
              Text(
                app.name,
                style: const TextStyle(
                  fontSize: 22,
                  fontWeight: FontWeight.w700,
                ),
              ),
              const SizedBox(height: 8),
              const Text(
                'Acá corre la Mini-App en su WebView aislado (demo de UI).',
                textAlign: TextAlign.center,
              ),
              const SizedBox(height: 24),
              ListenableBuilder(
                listenable: hub,
                builder: (context, _) => Text(
                  'window.Hub · sys.telemetry → ${hub.tempC.toStringAsFixed(1)} °C · ${hub.battery}% · +${hub.powerPct.round()}%',
                  textAlign: TextAlign.center,
                  style: const TextStyle(
                    fontFamily: kMono,
                    fontSize: 12,
                    color: HubColors.idle,
                  ),
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
