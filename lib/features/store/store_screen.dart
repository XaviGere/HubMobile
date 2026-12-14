import 'dart:async';

import 'package:flutter/material.dart';

import '../../core/mock_hub.dart';
import '../../core/theme.dart';
import '../../core/uninstall_dialog.dart';
import '../../core/widgets.dart';

/// UI-SPEC §3.4 — Catálogo modular.
class StoreScreen extends StatefulWidget {
  const StoreScreen({super.key});

  @override
  State<StoreScreen> createState() => _StoreScreenState();
}

class _StoreScreenState extends State<StoreScreen> {
  String _filter = 'Todos';

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Store'),
        actions: const [
          // Fase 1: catálogo empaquetado en assets.
          StatusBadge('OFFLINE CACHE', HubColors.warn, icon: Icons.cloud_off),
          SizedBox(width: 16),
        ],
      ),
      body: ListenableBuilder(
        listenable: hub,
        builder: (context, _) {
          final items = hub.packages.where(
            (p) => switch (_filter) {
              'Mini-Apps' => p.type == 'APP',
              'Scripts' => p.type == 'SCRIPT',
              _ => true,
            },
          );
          return ListView(
            padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
            children: [
              Row(
                children: [
                  for (final f in ['Todos', 'Mini-Apps', 'Scripts']) ...[
                    ChoiceChip(
                      label: Text(f),
                      selected: _filter == f,
                      onSelected: (_) => setState(() => _filter = f),
                    ),
                    const SizedBox(width: 8),
                  ],
                ],
              ),
              const SizedBox(height: 12),
              for (final p in items) ...[
                _PackageCard(p),
                const SizedBox(height: 10),
              ],
            ],
          );
        },
      ),
    );
  }
}

class _PackageCard extends StatelessWidget {
  const _PackageCard(this.p);
  final StorePackage p;

  @override
  Widget build(BuildContext context) {
    final cs = Theme.of(context).colorScheme;
    final size = p.sizeKb >= 1024
        ? '${(p.sizeKb / 1024).toStringAsFixed(1)} MB'
        : '${p.sizeKb} KB';

    final Widget action;
    if (p.busy) {
      action = const SizedBox(
        width: 24,
        height: 24,
        child: CircularProgressIndicator(strokeWidth: 2.5),
      );
    } else if (p.installed == null) {
      action = FilledButton(
        onPressed: () => hub.install(p),
        child: const Text('Instalar'),
      );
    } else if (p.hasUpdate) {
      action = FilledButton.tonal(
        onPressed: () => hub.install(p),
        child: const Text('Actualizar'),
      );
    } else {
      action = const OutlinedButton(onPressed: null, child: Text('Instalado'));
    }

    return Card(
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Row(
          children: [
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Flexible(
                        child: Text(
                          p.name,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(
                            fontSize: 16,
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                      ),
                      const SizedBox(width: 8),
                      StatusBadge(
                        p.type,
                        p.type == 'APP'
                            ? const Color(0xFF818CF8)
                            : const Color(0xFF38BDF8),
                      ),
                    ],
                  ),
                  const SizedBox(height: 4),
                  Text(
                    p.installed == null
                        ? 'v${p.available} · $size'
                        : p.hasUpdate
                        ? 'v${p.installed} → v${p.available} · $size'
                        : 'v${p.installed} · $size',
                    style: TextStyle(
                      fontFamily: kMono,
                      fontSize: 12,
                      color: cs.onSurfaceVariant,
                    ),
                  ),
                  const SizedBox(height: 8),
                  if (p.installed != null && p.shaVerified)
                    const StatusBadge(
                      'SHA256: Verificado',
                      HubColors.ok,
                      icon: Icons.verified,
                    ),
                ],
              ),
            ),
            const SizedBox(width: 8),
            action,
            if (p.installed != null && !p.busy)
              IconButton(
                tooltip: 'Desinstalar',
                visualDensity: VisualDensity.compact,
                onPressed: () => _uninstallPackage(context, p),
                icon: const Icon(Icons.delete_outline),
              ),
          ],
        ),
      ),
    );
  }
}

void _uninstallPackage(BuildContext context, StorePackage package) {
  final messenger = ScaffoldMessenger.of(context);
  unawaited(
    showUninstallPackageDialog(context, package.name).then((confirmation) async {
      if (confirmation == null) return;
      final removed = await hub.uninstallPackage(
        package.id,
        deleteData: confirmation.deleteData,
      );
      messenger.showSnackBar(
        SnackBar(
          content: Text(
            removed
                ? '${package.name} desinstalado'
                : 'No se pudo desinstalar ${package.name}',
          ),
        ),
      );
    }),
  );
}
