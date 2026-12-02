import 'package:flutter/material.dart';

/// Paleta normativa de docs/UI-SPEC.md §1.
class HubColors {
  static const bg = Color(0xFF0F1115);
  static const surface = Color(0xFF181B20);
  static const border = Color(0xFF242933);

  static const ok = Color(0xFF22C55E); // RUNNING / ONLINE / VERIFIED
  static const idle = Color(0xFF64748B); // IDLE / INSTALLED
  static const warn = Color(0xFFF59E0B); // WARN / THROTTLED
  static const err = Color(0xFFEF4444); // CRASHED / ERROR / KILL
}

/// Tipografía monoespaciada para logs, métricas y versiones.
const String kMono = 'monospace';

ThemeData buildHubTheme(Brightness brightness) {
  final dark = brightness == Brightness.dark;
  final base = ColorScheme.fromSeed(
    seedColor: HubColors.idle,
    brightness: brightness,
  );
  final scheme = base.copyWith(
    primary: dark ? const Color(0xFFE4E4E7) : const Color(0xFF18181B),
    onPrimary: dark ? HubColors.bg : Colors.white,
    surface: dark ? HubColors.bg : const Color(0xFFF4F4F5),
    onSurface: dark ? const Color(0xFFE4E4E7) : const Color(0xFF18181B),
    onSurfaceVariant: dark ? const Color(0xFF94A3B8) : const Color(0xFF52525B),
    surfaceContainer: dark ? HubColors.surface : Colors.white,
    surfaceContainerHigh: dark ? HubColors.border : const Color(0xFFE4E4E7),
    surfaceContainerLow: dark ? HubColors.surface : Colors.white,
    outlineVariant: dark ? HubColors.border : const Color(0xFFE4E4E7),
    error: HubColors.err,
  );

  return ThemeData(
    useMaterial3: true,
    brightness: brightness,
    colorScheme: scheme,
    scaffoldBackgroundColor: scheme.surface,
    dividerColor: scheme.outlineVariant,
    appBarTheme: AppBarTheme(
      backgroundColor: scheme.surface,
      surfaceTintColor: Colors.transparent,
      elevation: 0,
      scrolledUnderElevation: 0,
      titleTextStyle: TextStyle(
        fontSize: 22,
        fontWeight: FontWeight.w700,
        color: scheme.onSurface,
      ),
    ),
    cardTheme: CardThemeData(
      color: scheme.surfaceContainer,
      elevation: 0,
      margin: EdgeInsets.zero,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(16),
        side: BorderSide(color: scheme.outlineVariant),
      ),
    ),
    navigationBarTheme: NavigationBarThemeData(
      backgroundColor: scheme.surfaceContainer,
      indicatorColor: scheme.surfaceContainerHigh,
      surfaceTintColor: Colors.transparent,
    ),
    bottomSheetTheme: BottomSheetThemeData(
      backgroundColor: scheme.surfaceContainer,
      surfaceTintColor: Colors.transparent,
    ),
    chipTheme: ChipThemeData(
      side: BorderSide(color: scheme.outlineVariant),
      backgroundColor: scheme.surfaceContainer,
    ),
  );
}
