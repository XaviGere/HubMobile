# Reglas de Ingeniería y Ejecución

## Precedencia Documental
- Antes de crear o modificar pantallas, widgets o flujos de usuario, leer `docs/UI-SPEC.md` en su totalidad. Si una skill sugiere patrones distintos (ej. drawers laterales, menús anidados, mezclar apps y scripts en una grilla), **descartar la sugerencia de la skill** y respetar `docs/UI-SPEC.md`.
- Antes de escribir código nativo o de puente, verificar los contratos exactos en `docs/SDK-MCP-CONTRACT.md`.

## Estándares de Código
- **Flutter / Dart:**
  - Separación estricta entre capa de presentación (`features/<tab>/presentation`), lógica de estado y capa de plataforma (`core/platform/hub_channel.dart`).
  - Ningún widget debe invocar `MethodChannel` directamente; usar servicios tipados que serialicen/deserialicen los mensajes JSON-RPC.
  - Optimizar listas de logs en tiempo real (`ListView.builder` con buffer circular máximo de 2000 líneas en memoria para evitar OOM en la UI).
- **Kotlin / Android:**
  - Toda comunicación entre el proceso UI y `:python_worker` debe ser asíncrona y tolerante a reinicios del worker (reconexión automática de binders/streams si el Watchdog mata `:python_worker` por exceso de RAM).
  - Respetar el ciclo de vida de `PARTIAL_WAKE_LOCK`: liberarlo siempre en bloques `finally` o cuando se dispare el corte térmico.
- **Python (Chaquopy):**
  - Todo script ejecutado en el worker recibe inyectado el objeto `hub` y debe respetar `hub.is_cancelled()` en bucles largos.
  - Capturar `sys.stdout` y `sys.stderr` redirigiéndolos al logger nativo con timestamp y nivel (`INFO`, `WARN`, `ERROR`, `DATA`).

## Reglas de Frontera y Preparación Micro-Kernel
- **Enrutamiento obligatorio vía `SyscallDispatcher`:** Nunca implementar lógica de permisos o acceso a recursos dentro de los handlers individuales de Flutter o Chaquopy. Todo método del puente debe entrar por `SyscallDispatcher(pid, method, params)` en Kotlin.
- **Asignación y limpieza de `pid`:** Al iniciar un script o abrir un `WebView` de Mini-App, registrar su `pid` en la tabla de procesos activos (`ProcessTable`) y eliminarlo junto con sus suscripciones de `bus.subscribe` al finalizar o cerrarse.
- **Aislamiento de módulos:** Prohibido generar código de Mini-Apps o Scripts que accedan directamente a rutas absolutas del sistema de archivos Android o creen clientes MQTT propios; deben consumir siempre el SDK `Hub`.

## Calidad y Validación
- No dejar código simulado (`TODO` o mocks vacíos) en funciones críticas de seguridad (verificación SHA-256, validación de Bearer Token MCP, sandboxing de rutas de archivo).
- Cada cambio en contratos JSON-RPC o esquemas de `manifest.json` debe actualizarse simultáneamente en `docs/SDK-MCP-CONTRACT.md`.
