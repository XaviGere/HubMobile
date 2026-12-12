import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:modular_hub/core/mock_hub.dart';
import 'package:modular_hub/features/scripts/scripts_screen.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  testWidgets(
    'el panel de telemetría expandido se actualiza en vivo al iniciar y detener',
    (tester) async {
      debugDefaultTargetPlatformOverride = TargetPlatform.linux;
      final state = HubState();
      addTearDown(() {
        debugDefaultTargetPlatformOverride = null;
      });
      final heartbeat = state.scripts.firstWhere((s) => s.id == 'heartbeat');
      state.stop(heartbeat);

      await tester.pumpWidget(MaterialApp(home: ScriptsScreen(state: state)));

      await tester.tap(find.text('RAM'));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 250));
      expect(find.text('Sin módulos activos.'), findsOneWidget);

      state.start(heartbeat);
      await tester.pump();
      expect(find.text('SERVICIO ACTIVO'), findsOneWidget);
      expect(find.text('Sin módulos activos.'), findsNothing);
      expect(find.textContaining('hilo(s)'), findsOneWidget);

      state.stop(heartbeat);
      await tester.pump();
      expect(find.text('DETENIDO'), findsOneWidget);
      expect(find.text('Sin módulos activos.'), findsOneWidget);
      state.dispose();
      debugDefaultTargetPlatformOverride = null;
    },
  );
}
