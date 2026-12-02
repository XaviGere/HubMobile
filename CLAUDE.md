# CLAUDE.md — Modular Hub (Android / Flutter + Kotlin + Chaquopy)

## 1. Jerarquía de Autoridad (Regla Estricta)
Este repositorio sigue un modelo de desarrollo dirigido por especificaciones (*Spec-Driven Development*). Ante cualquier conflicto, ambigüedad o colisión de criterios durante la generación de código o diseño:

1. **`docs/UI-SPEC.md` (Máxima Autoridad Visual y de Interacción):** Tiene prioridad absoluta sobre cualquier skill de diseño, librería de componentes por defecto o heurística del modelo. Las skills deben utilizarse para asistir en la implementación, pero **nunca** pueden alterar la navegación, jerarquía de pantallas, flujos de interacción (tap vs. long-press), paletas base ni controles de telemetría definidos en `docs/UI-SPEC.md`.
2. **`docs/ARCHITECTURE.md`:** Define los límites de procesos Android, aislamiento de Chaquopy, Foreground Services, watchdogs térmicos/RAM y transporte MQTT/MCP.
3. **`docs/SDK-MCP-CONTRACT.md`:** Define los esquemas JSON-RPC 2.0, estructura de paquetes `.zip`, permisos granulados y el servidor MCP embebido.
4. **Skills y Reglas Generales (`.claude/rules/`):** Se aplican únicamente en todo aquello que no contradiga los documentos anteriores.

---

## 2. Resumen del Sistema
- **Contenedor Base (Host):** Flutter (Material 3, Dark Slate/Zinc por defecto) en el proceso principal de UI.
- **Motor Nativo y Orquestador:** Kotlin en Android (`MethodChannel` + `EventChannel`). El `HubCoreService` (Foreground Service, proceso principal) es dueño del orquestador, KV, Watchdog, MQTT y MCP; un servicio aislado `android:process=":python_worker"` ejecuta solo Chaquopy (CPython ARM64) y es descartable (ver `docs/ARCHITECTURE.md` §1).
- **Módulos Dinámicos (`.zip`):** Descargados bajo demanda desde un catálogo remoto (`catalog.json`) con verificación SHA-256:
  - **Mini-Apps:** Web apps estáticas (HTML/JS/CSS) ejecutadas en `WebView` aislado con puente `window.Hub`.
  - **Scripts:** Archivos `.py` ejecutados en hilos gestionados dentro de `:python_worker` con puente `import hub`.
- **Conectividad IoT (ESP32):** Cliente MQTT nativo compartido en Kotlin (soporta red local y brokers externos en la nube) + descubrimiento mDNS/NSD en LAN.
- **Interfaz para IA Externa (MCP Server):** Servidor MCP embebido en el Hub (transporte Streamable HTTP/SSE + Bearer Token en LAN, y puente opcional MCP-over-MQTT para acceso remoto).

---

## 3. Comandos y Convenciones de Proyecto
- **Estructura esperada:**
  - `/lib/` -> Capa Flutter (UI, estado, repositorios de catálogo y canales nativos).
  - `/android/app/src/main/kotlin/.../` -> `HubCoreService` (orquestador, Watchdog térmico/RAM, cliente MQTT, servidor MCP, SQLite/KV Store) y `PythonWorkerService` (Chaquopy, proceso `:python_worker`).
  - `/docs/` -> Especificaciones normativas (`UI-SPEC.md`, `ARCHITECTURE.md`, `SDK-MCP-CONTRACT.md`).
  - `/.claude/rules/` -> Reglas operativas de implementación.
- **Fase 1 — Hub local funcional (actual):** todo lo de abajo excepto MQTT y MCP. El Hub corre 100 % local: catálogo `catalog.json` empaquetado en los assets, una Mini-App de prueba y un Script de prueba. Las secciones MCP y MQTT de `Perfil` se muestran deshabilitadas ("Próximamente").
- **Orden de implementación obligatorio (MVP Vertical):**
  1. Servicio Kotlin aislado (`:python_worker`) + Chaquopy + captura `stdout`/`stderr` + Watchdog RAM/Térmico.
  2. Instalador de paquetes `.zip` con validación SHA-256 + almacenamiento KV aislado en SQLite.
  3. Puente JSON-RPC 2.0 (`window.Hub` y `import hub`) + Cliente MQTT nativo *(MQTT: Fase 2)*.
  4. Servidor MCP embebido del Hub *(Fase 2)*.
  5. Pantallas de UI según `docs/UI-SPEC.md` y primer módulo real (Mapa de comercios).

---

## 4. Restricciones Críticas
- **Nunca** ejecutar Chaquopy en el hilo principal ni dentro del proceso de UI de Flutter.
- **Nunca** exponer secretos o API keys en texto plano dentro de scripts o mini-apps; inyectarlos vía `ENV` desde `FlutterSecureStorage` / Android Keystore.
- **Nunca** omitir el `foregroundServiceType` en Android 14+ ni los bloqueos de seguridad de red/archivos por manifiesto.
