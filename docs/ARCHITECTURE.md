# ARCHITECTURE.md — Arquitectura Técnica del Sistema

## 1. Topología de Procesos Android
El Hub opera bajo un esquema multiproceso para garantizar aislamiento de fallos, medición real de memoria y supervivencia en segundo plano:

1. **Proceso Principal (`com.modularhub.app`) — "Core del Hub":**
   - Aloja el motor de Flutter (UI de las 4 pestañas) y los `WebView` aislados de las Mini-Apps.
   - Aloja el `HubCoreService` (`ForegroundService` con `foregroundServiceType="specialUse|connectedDevice"`), que es el dueño de todo lo que debe sobrevivir a un fallo de Python:
     - **Orquestador** (registro de módulos, instalador `.zip`, KV Store SQLite, enrutador JSON-RPC del puente).
     - **Watchdog de Telemetría, RAM y Temperatura** (es quien decide matar/reiniciar el worker).
     - **Cliente MQTT nativo** (Eclipse Paho / HiveMQ MQTT Client) compartido por todo el sistema.
     - **Servidor MCP embebido** (Ktor CIO HTTP/SSE) para agentes IA externos.
   - Flutter habla con el Core mediante `MethodChannel` (comandos) y `EventChannel` (logs, telemetría, estados). El comando `uninstallPackage` recibe `{moduleId, deleteData?}`; `deleteData` es booleano, por defecto `false`, y cuando es `true` el Core borra también el KV aislado del módulo después de detener sus procesos y cerrar la tarea de su Mini-App si estaba abierta.

### 1.1. Ciclo de vida del Foreground Service (política de batería)
El `HubCoreService` **no** vive en foreground de forma permanente: sólo se mantiene activo mientras exista un motivo real:

1. Algún script en estado `RUNNING` o en cola de arranque.
2. Alguna Mini-App con `background: true` abierta (su sesión/`pid` sigue viva).
3. El ajuste `Mantener Hub activo en segundo plano` de `Perfil` encendido (persistido en SharedPreferences del proceso principal, por defecto **apagado**).

Reglas operativas:
- La UI de Flutter abierta **no** es motivo: mientras está abierta el servicio puede estar ligado/iniciado, pero al cerrarse la UI (unbind total) o en `onTaskRemoved`, si no hay motivos, el servicio entra en un período de gracia de **30 segundos** y luego hace `stopForeground` + `stopSelf`, desliga `:python_worker` y termina su proceso (el worker nunca queda vivo sin scripts).
- Cuando hay motivos el servicio se auto-inicia (`START_STICKY`); sin motivos responde `START_NOT_STICKY` para que Android no lo reviva. La política se re-evalúa ante cada cambio de estado de procesos.
- `:python_worker` sólo se enlaza cuando hay scripts que correr; al quedar vacío se desenlaza y se mata su proceso.
- La notificación del FGS explica el motivo activo (`2 scripts corriendo`, `Mapa Comercios en segundo plano`, `Modo siempre activo`) y tiene una acción **`Apagar Hub`**.
- **`Apagar Hub`** (desde la notificación o desde `Perfil` con confirmación): detiene todos los scripts (Kill All), cierra las tareas de todas las Mini-Apps (`MiniAppActivity.closeAll`), termina el worker y hace `stopForeground` + `stopSelf`, ignorando el ajuste keep-alive.
- Flutter tolera el servicio detenido: `ensureCoreStarted` lo vuelve a levantar al abrir una mini-app o iniciar un script, y el resto de comandos lo enlazan con `BIND_AUTO_CREATE`. El muestreo de telemetría nativo no corre cuando no hay módulos activos (ver §3).

2. **Proceso Worker (`com.modularhub.app:python_worker`) — "Sandbox de Python":**
   - Aloja únicamente el `PythonWorkerService` (servicio *bound*, sin FGS propio: hereda la prioridad del `HubCoreService` que lo enlaza con `BIND_AUTO_CREATE | BIND_IMPORTANT`).
   - Ejecuta el intérprete CPython embebido vía **Chaquopy** (ARM64) y el pool de hilos de scripts.
   - Se comunica con el Core por **AIDL/Binder**: el Core envía comandos (`start`, `stop`, `kill`); el worker devuelve logs, estados y las llamadas JSON-RPC de `import hub`, que el Core resuelve (KV, MQTT, notificaciones) y responde.
   - Es **descartable**: si el Watchdog lo mata (Nivel 3), MQTT, MCP, KV y la UI siguen vivos; el Core relanza el worker y reconecta el Binder.

> **Por qué esta división:** el worker es el único proceso que puede colgarse o quedarse sin memoria por culpa de código de terceros. Todo lo que es "del Hub entero" (MQTT, MCP, datos) vive fuera de él para que un script roto no corte la conexión con los ESP32 ni con la IA.
>
> **Por qué `specialUse` y no `dataSync`:** desde Android 15, los FGS `dataSync` tienen un límite de 6 h por cada 24 h; los scripts del Hub pueden correr indefinidamente. `specialUse` requiere declarar la propiedad `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE` en el manifiesto.

### 1.2. Mantenimiento de módulos: caché, RAM y exportación de logs
- **Limpiar caché** (detalle de Mini-App): borra los archivos temporales del módulo (`cacheDir/modules/<id>`) y la caché del WebView. **Limitación de plataforma:** Android no permite limpiar la caché del WebView por origen; todas las mini-apps comparten el mismo perfil de WebView del proceso principal, así que la limpieza afecta la caché web de todas las mini-apps (sólo caché efímera: nunca KV, DOM storage ni archivos instalados).
- **RAM de Mini-App:** el WebView corre en el proceso principal junto con la UI de Flutter, por lo que la memoria **no se puede atribuir por mini-app**. El detalle muestra el PSS real total del proceso principal, etiquetado como compartido. La RAM por proceso sí se atribuye en `:python_worker` (Watchdog, §3).
- **Exportar Log** (detalle de script): el log en memoria se escribe en `cacheDir/shared_logs/<id>-<ts>.log` y se comparte con el share sheet de Android vía `FileProvider` (`exported=false`, paths limitados a `shared_logs/`, grant temporal de lectura). Los exports viejos del mismo script se borran al exportar de nuevo.
- **Exención Doze** (Perfil): muestra el estado real (`PowerManager.isIgnoringBatteryOptimizations`) y abre `Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` (lista de exenciones del sistema; no se usa `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` porque exige justificación ante Google Play).

---

## 2. Gestión de Ejecución de Scripts (Chaquopy + Kotlin)
- **Configuración de ejecución por script** (persistida en SharedPreferences del proceso principal, editable en `Config` del detalle, UI-SPEC §3.3): política de reinicio (`no`/`on-failure`/`always`), máximo de reintentos, WakeLock, modo concurrente/exclusivo y prioridad de hilo. El Core la lee al arrancar el script y la envía al worker como `configJson` en el mismo comando AIDL `startScript` (worker y core se distribuyen en el mismo APK, así que el cambio de firma es atómico; la tolerancia a reinicios del worker se mantiene porque los scripts pendientes se re-encolan con su config al reconectar el Binder).
- **Política de reinicio:** el Core relanza el script cuando termina con error (`CRASHED`) o cuando muere el worker (la muerte del worker cuenta como fallo). `on-failure` relanza sólo tras fallos; `always` relanza también tras paradas limpias; `no` nunca relanza. Nunca se relanza lo que el usuario detuvo manualmente. El contador de fallos consecutivos se resetea ante una parada limpia o un arranque manual, se limita por `maxRetries` y cada relanzamiento espera 2 s para evitar bucles de crash.
- **WakeLock:** mientras haya al menos un script `RUNNING` con WakeLock activado, el Core mantiene un `PARTIAL_WAKE_LOCK` con timeout de seguridad de 6 h, liberado en cuanto no queda ninguno (detención manual, crash o corte del Watchdog), en `onDestroy` y siempre en `finally`.
- **Pool de Hilos:** Kotlin administra un `ExecutorService` que invoca funciones Python dentro de Chaquopy.
  - Modo `concurrent`: Múltiples scripts I/O-bound comparten el intérprete en hilos distintos bajo el GIL.
  - Modo `exclusive`: el hilo del script adquiere un lock global del worker (`_ExecutionGate` en `hub_runtime.py`, implementado con `threading.Condition`): espera a que no haya ningún otro script corriendo y, mientras corre, los demás arranques se encolan; los exclusivos en espera tienen preferencia para evitar inanición. El arranque del hilo no bloquea el executor del bridge: la espera ocurre dentro del propio hilo del script.
- **Prioridad de hilo:** `Background` aplica `setpriority(PRIO_PROCESS, tid, 10)` (nice +10) al TID nativo del hilo del script vía `os.setpriority` al inicio del hilo; `Default` no modifica la prioridad.
- **Cancelación y Hard-Kill:**
  - *Nivel 1 (Cooperativo):* `hub.is_cancelled()` cambia a `True`.
  - *Nivel 2 (Asincrónico):* Inyección de `KeyboardInterrupt` en el `thread_id` mediante `ctypes.pythonapi.PyThreadState_SetAsyncExc`.
  - *Nivel 3 (Proceso):* Si el script bloquea el GIL o supera el Hard Limit de RAM sin responder en 3 segundos, el Watchdog (en el proceso principal) mata `:python_worker` mediante `Process.killProcess(pid)` y relanza los scripts marcados con `restart_policy: "always"`. MQTT, MCP y KV no se ven afectados.
- **Dependencias Base Precompiladas en Gradle:**
  `requests`, `httpx`, `websockets`, `paho-mqtt`, `beautifulsoup4`, `lxml`, `pydantic`, `numpy`, `cryptography`, `pyyaml`, `python-dateutil`.

---

## 3. Motor de Telemetría, Temperatura y Consumo Proporcional
El Watchdog nativo (`core/Watchdog.kt` + lógica pura testeable en `core/WatchdogLogic.kt`) corre en el proceso principal con un ciclo de muestreo cada **5 segundos**, activo **sólo** mientras haya módulos activos, el modo siempre activo esté encendido o una calibración de línea base esté en curso (nunca muestrea con el Hub dormido, ver §1.1). Recolecta:
- **RAM física real (`PSS`):** `ActivityManager.getProcessMemoryInfo()` sobre el PID de `:python_worker`.
- **Temperatura y Corriente de Batería:** `Intent.ACTION_BATTERY_CHANGED` (`EXTRA_TEMPERATURE`, décimas de °C) y `BatteryManager.BATTERY_PROPERTY_CURRENT_NOW`.
- **Normalización de corriente (heurística documentada):** la mayoría de los equipos reporta µA con signo negativo al descargar; otros reportan mA o con signo positivo. Magnitudes >= 10000 se interpretan como µA y se dividen por 1000; menores se asumen ya en mA. El resultado es corriente de descarga en mA en valor absoluto (`CurrentNormalizer`).
- **Cálculo de Consumo Proporcional Anormal:**
  1. El Hub mantiene una **Línea Base (`baseline_ma`)** persistida en el proceso principal: un promedio móvil exponencial (α=0.2) alimentado sólo con muestras en reposo (sin scripts ni mini-apps activas) cuando el servicio está vivo, más el botón **Calibrar línea base** de `Perfil`, que mide en reposo durante ~30 s y guarda el promedio (si hay módulos activos, la calibración se rechaza y la UI avisa que hay que detenerlos primero).
  2. Con módulos activos, calcula el ratio: `ratio = current_ma / baseline_ma` (sin baseline no se evalúa consumo).
  3. Cada módulo puede definir su propio umbral `(max_temp_c, max_power_ratio, max_ram_mb)` o heredar el global de `Perfil` — cadena de resolución: override de la UI > `thresholds` del `manifest.json` > global. Si se supera el umbral durante más de `grace_period_sec` (default `60s`), se aplica la acción configurada (`warn`, `throttle`, `stop`).
- **Atribución en v1:** RAM, temperatura y corriente no son atribuibles por script (todos comparten `:python_worker` y las mini-apps comparten el proceso principal); cada métrica global se evalúa contra el umbral efectivo de **cada** módulo activo y la acción cae sobre los módulos cuyo umbral individual fue violado.
- **Acciones:**
  - `warn`: notificación de alerta + log.
  - `stop`: detiene el script/mini-app cuyo umbral se violó.
  - `throttle`: en v1 no hay mecanismo de estrangulamiento de CPU por hilo, así que se implementa como `stop` de los scripts no críticos del módulo afectado (los críticos son los de `restart_policy: "always"`); queda documentado para cuando exista el scheduler de la v2.
  - **RAM del worker sobre el hard limit global:** Nivel 3 inmediato (sin grace period) — matar `:python_worker` y relanzar sólo los scripts con `restart_policy: "always"` (§2).
- **Telemetría en vivo:** cada muestra se emite por el `EventChannel` (`type="telemetry"`) con RAM del worker vs límite, temperatura, corriente, baseline y ratio, que consume el panel de la pestaña `Scripts`.

---

## 4. Conectividad con Hardware (ESP32)
- **Red Local (LAN / SoftAP):**
  - Descubrimiento automático vía `NsdManager` (mDNS) para resolver dispositivos `.local`.
  - Conexión directa por MQTT local, WebSocket o HTTP desde Mini-Apps o Scripts.
- **Redes Externas (4G / Internet):**
  - Cliente MQTT nativo en Kotlin conectado a un broker externo (TLS/SSL).
  - Tanto las Mini-Apps (`Hub.mqtt.publish`) como los Scripts (`hub.mqtt.publish`) — ambos mapeados al método `mqtt.publish` del puente — y la IA externa (vía MCP) comparten la misma conexión persistente del Hub, evitando múltiples sockets abiertos y ahorrando batería.

---

## 5. Servidor MCP Embebido del Hub (Gateway Único)
- **Alcance:** Un único servidor MCP corre en el `HubCoreService` (proceso principal) y actúa como agregador dinámico de todo el ecosistema.
- **Registro dinámico de herramientas** (nombres exactos y esquemas en `docs/SDK-MCP-CONTRACT.md` §3):
  - Herramientas base del sistema, con prefijo `hub_` (ej. `hub_control_script`, `hub_module_kv`, `hub_mqtt_publish`).
  - Herramientas de módulos: Al instalar una Mini-App o Script que declare `"mcp_tools"` en su `manifest.json`, el Hub las registra automáticamente como `mod__<module_id>__<tool_name>` y enruta las llamadas de la IA hacia el script o handler correspondiente. Al desinstalar el módulo, se eliminan y se emite `notifications/tools/list_changed`.
- **Transporte Dual:**
  1. **LAN:** HTTP/SSE local en `http://<IP_LOCAL>:<PUERTO>/mcp` protegido por `Authorization: Bearer <TOKEN>`.
  2. **Remoto (opcional):** Suscripción al tópico MQTT `hub/<device_id>/mcp/req` y respuesta en `hub/<device_id>/mcp/res` con el mismo payload JSON-RPC 2.0, permitiendo que un cliente MCP remoto opere el teléfono sin abrir puertos.

---

## 6. Preparación Estructural para Micro-Kernel en User-Space (Roadmap v2)
El sistema nace como un orquestador sobre Android/Kotlin (v1), pero debe incorporar desde el inicio **3 primitivas de aislamiento** para evolucionar hacia un Micro-Kernel en espacio de usuario sin romper compatibilidad con los módulos existentes:

1. **Identificador de Proceso Virtual (`pid`) y `SyscallDispatcher` Único:**
   - Cada instancia de Mini-App abierta o Script ejecutado recibe un `pid` numérico efímero asignado por Kotlin.
   - Todas las operaciones de E/S (KV Store, MQTT, GPS, notificaciones, red) deben atravesar obligatoriamente un único enrutador nativo (`SyscallDispatcher.dispatch(pid, method, params)`), el cual resuelve el `module_id` asociado al `pid` y verifica sus capacidades declaradas en `manifest.json`.
2. **Bus IPC en Memoria (`MutableSharedFlow`):**
   - El orquestador mantiene un bus de eventos Pub/Sub interno en Kotlin para comunicación desacoplada de baja latencia entre módulos activos (`pid` origen -> tópicos internos -> `pid` suscriptores), independiente de la persistencia en SQLite.
3. **Frontera Única de E/S (Zero Direct System Calls):**
   - Ningún módulo puede invocar APIs del sistema operativo ni abrir sockets MQTT/hardware directamente; toda interacción pasa por `window.Hub` (JS) o `hub` (Python).

> **Ubicación y terminología:** el `SyscallDispatcher`, la `ProcessTable` y el Bus IPC viven en el `HubCoreService` (proceso principal, §1). Las llamadas de `import hub` llegan desde `:python_worker` por Binder y entran al mismo dispatcher que las de `window.Hub`. El `pid` virtual del Hub **no** es el PID de Linux/Android: cuando este documento habla de matar un proceso del sistema (`Process.killProcess`) se refiere al PID del proceso Android.

> **Límite conocido de la v1 (Python):** todos los scripts comparten un único intérprete CPython en `:python_worker`, así que un script malicioso podría manipular el runtime (`hub_runtime`) e invocar syscalls con el `pid` de otro script. El `pid` es confiable para Mini-Apps (un WebView por sesión, el puente lo adjunta el nativo) y para separar scripts *bien comportados*, pero **no** es una frontera de seguridad entre scripts de terceros. Mitigación v1: instalar sólo scripts de fuentes confiables (catálogo propio con SHA-256). Solución v2: un proceso/intérprete por script o el runtime WebAssembly.

### Evolución Futura (v2 — Micro-Kernel Completo)
Sobre las primitivas anteriores, la v2 incorporará sin modificar el contrato de los módulos:
- **Scheduler Cooperativo / Time-Slicing:** Planificador interno con estados de proceso (`READY`, `RUNNING`, `SUSPENDED`, `THROTTLED`) y cuotas de CPU por `pid`.
- **Auditoría y Cuotas por Syscall:** Rate-limiting y contabilización exacta de tráfico de red, lecturas/escrituras SQLite y publicaciones MQTT por `pid`.
- **Runtime WebAssembly (WAMR/Wasmtime) opcional:** Soporte para módulos compilados con aislamiento estricto de memoria lineal y *fuel metering* de instrucciones. **No es el motor principal**: Python (Chaquopy) + WebViews siguen siendo el camino por defecto porque permiten escribir un scraper o una automatización en minutos; WASM queda reservado para módulos de terceros que necesiten aislamiento fuerte (ver límite conocido arriba).
- **Proceso por script para permisos de alto riesgo:** los scripts que declaren `ui_automation`, `local_ai` o `headless_browser` correrán en su propio proceso/intérprete (`:python_worker_<n>`), para que el `pid` vuelva a ser una frontera de seguridad real (ver §7).

---

## 7. Roadmap de Capacidades Avanzadas (v2 / v3 — Sub-sistemas Nativos)

Las siguientes capacidades no se implementan mediante librerías pesadas dentro de Chaquopy, sino como **Servicios Nativos del Micro-Kernel en Kotlin** expuestos como syscalls estándar a Mini-Apps (`window.Hub`) y Scripts (`hub`). Todas entran por el `SyscallDispatcher` (§6) y sus contratos viven en `docs/SDK-MCP-CONTRACT.md` §4.

1. **Automatización de Interfaz del Sistema (`ui.*` — Control de otras Apps):**
   - **Implementación nativa:** `HubAccessibilityService` (Android `AccessibilityService`) con `canRetrieveWindowContent="true"` y `canPerformGestures="true"`.
   - **Capacidades:** Lectura del árbol de nodos (`AccessibilityNodeInfo`), búsqueda por texto/ID, clics programáticos (`performAction`) y gestos táctiles (`dispatchGesture`). Cubre el caso "clicker automático y triggers".
   - **Seguridad:** Requiere permiso explícito `"ui_automation"` en `manifest.json`, lista blanca opcional de paquetes objetivo (`packageNames`) y activación manual del usuario en Ajustes de Accesibilidad de Android.

2. **Automatización Web Headless (`browser.*` — Alternativa nativa a Selenium/Playwright):**
   - **Implementación nativa:** Pool de instancias `android.webkit.WebView` off-screen (Chromium del sistema) gestionadas en Kotlin.
   - **Capacidades:** Navegación con sesiones/cookies aisladas por `pid`, inyección y evaluación de JavaScript (`evaluateJavascript`), espera por selectores DOM y extracción de contenido dinámico renderizado. Para el script se siente como Playwright (`page = hub.browser.open(url)`, `page.fill`, `page.click`, `page.dom()`).
   - **Seguridad:** Permiso `"headless_browser"`, límite máximo de instancias simultáneas (default: 2) y liberación automática al finalizar el `pid`.

3. **Inferencia de IA Local (`ai.*` — Ejecución On-Device, bidireccional):**
   - **Implementación nativa:** Motor **Google LiteRT / LiteRT-LM** (`com.google.ai.edge.litertlm:litertlm-android`) con aceleración por GPU (OpenCL) y NPU del SoC.
   - **Gestión de modelos:** Los modelos cuantizados (`.litertlm` / `.tflite` en INT4/Q8) se distribuyen como paquetes descargables desde la pestaña `Store` (tipo `MODEL`) hacia el almacenamiento interno del Hub (nunca empaquetados dentro del APK).
   - **Control de recursos:** Permiso `"local_ai"`, propietario único de sesión (*Single-Owner Executor*) con cola de inferencia y reutilización de KV-cache entre turnos, y suspensión automática por Watchdog si la temperatura de batería supera el umbral térmico configurado. Modelos de ~2B–4B parámetros requieren un teléfono con 8 GB de RAM o más.
   - **Bidireccional (IA → Apps):** con `allow_tools`, el modelo local puede invocar las `mcp_tools` de los módulos instalados a través del mismo registro que usa el servidor MCP (`mod__<id>__<tool>`). Cada herramienta se ejecuta con el `pid` y los permisos **de su propio módulo**, nunca con los del que hizo la consulta, y el usuario habilita en `Perfil` qué módulos exponen herramientas a la IA local.

4. **Widgets de pantalla de inicio (`widget.*`):**
   - **Implementación nativa:** `AppWidgetProvider` de Android (vía `home_widget` en Flutter) que lee un snapshot de SQLite/`SharedPreferences` **sin abrir la app**.
   - **Uso:** un script (ej. noticias matutinas, estado de sensores ESP32) termina y llama `widget.update(widget_id, data)`. Permiso `"widgets"`.
   - **Nombre:** se usa `widget.*` y no `ui.updateWidget` para no mezclarlo con `ui.*`, que exige el permiso de alto riesgo `ui_automation`.

5. **Ejecución programada (`triggers` en `manifest.json`):**
   - **Implementación nativa:** `WorkManager` (tareas periódicas o a hora fija, ej. 07:00) que arranca el script en el worker aunque la app esté cerrada.
   - **Uso:** scraper de noticias matutino → guarda en KV → `widget.update`. Respeta los umbrales de batería/temperatura y las restricciones de Doze de Android (la hora es aproximada, no exacta al segundo).

6. **Red local y auditoría de seguridad (scripts Python con permiso `network`):**
   - **Se puede:** sockets TCP/UDP, escaneo de puertos, *banner grabbing* y descubrimiento ARP/mDNS **en redes propias o autorizadas**.
   - **Límite físico sin root:** el Wi-Fi del teléfono no puede entrar en *modo monitor* ni capturar tráfico ajeno. Para análisis Wi-Fi se usa un **ESP32 en modo promiscuo** como sensor externo (por MQTT o USB) y el Hub como pantalla de análisis.
   - **Límite de mediación (v1):** Chaquopy no puede interceptar los sockets que abre Python (`requests`, `socket`), así que el tráfico de red de los scripts **no** pasa por el `SyscallDispatcher`; el permiso `network` es declarativo (se muestra al instalar y se audita), no una barrera técnica. MQTT y hardware sí son exclusivos del Hub (§6.3).

### Riesgo y orden de los sub-sistemas
`ui_automation` puede leer contraseñas y mensajes de otras apps, y `local_ai` puede ocupar 2–3 GB de RAM y calentar el teléfono. Por el límite del intérprete compartido (§6), **estos permisos no se conceden a scripts que corran en el intérprete compartido**: requieren el proceso por script de la v2 o quedan restringidos a Mini-Apps (cuyo `pid` sí es confiable). Orden sugerido: widgets + triggers → browser headless → IA local → automatización de UI.

---

## 8. Ejecución Híbrida Opcional Celular ↔ PC (`ExecutionTarget`)

El Hub es **local-first**: todo funciona offline en el teléfono (repartos, mapa de clientes, sensores en LAN). La PC es un **acelerador opcional** que el usuario habilita para tareas pesadas (scraping masivo, IA grande, auditoría de red), sin gastar batería del teléfono.

### 8.1. Campo `target` por script
Cada script declara en `manifest.json` (y el usuario puede sobrescribir en `Config`):
- `"local"` *(default)*: corre siempre en el teléfono.
- `"remote_pc"`: corre en la PC; si la PC no está disponible, el job falla con error claro (no cae a local).
- `"auto"`: corre en la PC si su heartbeat responde en < 500 ms; si no, cae a local en el teléfono.

Un interruptor global en `Perfil` (`Delegar a la PC`) apaga toda la delegación; con él apagado, todo es `local`.

### 8.2. Componentes
- **Hub (teléfono):** el `SyscallDispatcher` agrega un `ExecutionRouter` que decide dónde corre cada job según `target`, el interruptor global y la disponibilidad de la PC.
- **Hub Worker de PC (`hub-pc-worker`):** proceso Python en la PC con el mismo runtime `hub` (misma API), que se anuncia por heartbeat y ejecuta jobs.
- **Transporte:** el mismo cliente MQTT del Hub (`hub/<device_id>/jobs/req|res|log`) o WebSocket en LAN; para fuera de casa, la PC y el teléfono pueden estar en la misma red privada (ej. Tailscale).
- **Syscalls remotas:** un script corriendo en la PC sigue llamando `hub.kv`, `hub.mqtt`, etc.; esas llamadas viajan de vuelta al teléfono y pasan por el `SyscallDispatcher` con el `pid` del job. El estado (KV) vive en el teléfono.

### 8.3. Seguridad de la delegación (obligatorio)
- **Nunca se envía código por la red.** Un job contiene `module_id`, `version`, `sha256`, `pid` y `args`; la PC sólo ejecuta módulos que ya tiene instalados desde el catálogo propio y cuyo SHA-256 coincide.
- **Emparejamiento explícito:** la PC se vincula una vez con el teléfono (código/QR) y ambos guardan un token; todo mensaje va autenticado (TLS + token) y la PC rechaza jobs de dispositivos no emparejados.
- **Permisos iguales en ambos lados:** la PC aplica los mismos permisos del `manifest.json` y los umbrales de recursos; `ui_automation` y `widget.*` son exclusivos del teléfono y nunca se delegan.
- **Logs y estado** del job remoto se ven en la Consola y Telemetría del script como si corriera local, con una etiqueta `PC`.

---

## 9. Actualización del Hub

La app puede actualizarse desde el release fijo `latest-dev` del repositorio sin que el usuario descargue el APK manualmente:

- **Contrato de versión:** el CI publica `version.json` junto al APK con `build` (versionCode entero), `version_name`, `sha256`, `size_bytes`, `commit` y `published_at`. El cliente valida esquema, rangos y URL antes de usarlo; el JSON está limitado a 64 KB y el APK a 300 MB.
- **Descarga y verificación:** `HubUpdater` descarga el APK únicamente por HTTPS (siguiendo redirecciones sólo hacia HTTPS), calcula SHA-256 en streaming, reporta progreso por `EventChannel` (`type="hub_update"`) y descarta el archivo si el tamaño o el hash no coinciden exactamente con `version.json`.
- **Instalación:** se usa la API `PackageInstaller` con sesión y `PendingIntent` propio (`exported=false`), no `FileProvider`. Si Android requiere permiso de orígenes desconocidos, la app abre `ACTION_MANAGE_UNKNOWN_APP_SOURCES` para este paquete y la UI explica el estado.
- **Requisito de firma estable:** Android sólo instala la actualización si el APK nuevo conserva el mismo certificado de firma. Ante `STATUS_FAILURE_CONFLICT` o `STATUS_FAILURE_INCOMPATIBLE`, el Hub informa que el APK está firmado con otra clave y pide desinstalar una vez e instalar manualmente (exportando antes los datos).
- **Limpieza:** los APK temporales de `cacheDir/updates` se borran al arrancar el Core; la descarga e instalación nunca corren en el hilo principal.
