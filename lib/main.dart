import 'package:flutter/material.dart';

import 'core/mock_hub.dart';
import 'core/theme.dart';
import 'features/apps/apps_screen.dart';
import 'features/profile/profile_screen.dart';
import 'features/scripts/scripts_screen.dart';
import 'features/store/store_screen.dart';

void main() => runApp(const ModularHubApp());

class ModularHubApp extends StatelessWidget {
  const ModularHubApp({super.key});

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: hub,
      builder: (context, _) => MaterialApp(
        title: 'Modular Hub',
        debugShowCheckedModeBanner: false,
        theme: buildHubTheme(Brightness.light),
        darkTheme: buildHubTheme(Brightness.dark),
        themeMode: hub.themeMode,
        home: const HubShell(),
      ),
    );
  }
}

/// UI-SPEC §2: barra inferior fija con exactamente 4 pestañas.
class HubShell extends StatefulWidget {
  const HubShell({super.key});

  @override
  State<HubShell> createState() => _HubShellState();
}

class _HubShellState extends State<HubShell> {
  int _index = 0;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: IndexedStack(
        index: _index,
        children: [const AppsScreen(), ScriptsScreen(), const StoreScreen(), const ProfileScreen()],
      ),
      bottomNavigationBar: NavigationBar(
        selectedIndex: _index,
        onDestinationSelected: (i) => setState(() => _index = i),
        destinations: const [
          NavigationDestination(
              icon: Icon(Icons.apps_outlined), selectedIcon: Icon(Icons.apps), label: 'Apps'),
          NavigationDestination(
              icon: Icon(Icons.terminal_outlined),
              selectedIcon: Icon(Icons.terminal),
              label: 'Scripts'),
          NavigationDestination(
              icon: Icon(Icons.storefront_outlined),
              selectedIcon: Icon(Icons.storefront),
              label: 'Store'),
          NavigationDestination(
              icon: Icon(Icons.person_outline), selectedIcon: Icon(Icons.person), label: 'Perfil'),
        ],
      ),
    );
  }
}
