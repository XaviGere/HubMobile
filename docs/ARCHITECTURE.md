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
   - Flutter habla con el Core mediante `MethodChannel` (comandos) y `EventChannel` (logs, telemetría, estados).
2. **Proceso Worker (`com.modularhub.app:python_worker`) — "Sandbox de Python":**
   - Aloja únicamente el `PythonWorkerService` (servicio *bound*, sin FGS propio: hereda la prioridad del `HubCoreService` que lo enlaza con `BIND_AUTO_CREATE | BIND_IMPORTANT`).
   - Ejecuta el intérprete CPython embebido vía **Chaquopy** (ARM64) y el pool de hilos de scripts.
   - Se comunica con el Core por **AIDL/Binder**: el Core envía comandos (`start`, `stop`, `kill`); el worker devuelve logs, estados y las llamadas JSON-RPC de `import hub`, que el Core resuelve (KV, MQTT, notificaciones) y responde.
   - Es **descartable**: si el Watchdog lo mata (Nivel 3), MQTT, MCP, KV y la UI siguen vivos; el Core relanza el worker y reconecta el Binder.

> **Por qué esta división:** el worker es el único proceso que puede colgarse o quedarse sin memoria por culpa de código de terceros. Todo lo que es "del Hub entero" (MQTT, MCP, datos) vive fuera de él para que un script roto no corte la conexión con los ESP32 ni con la IA.
>
> **Por qué `specialUse` y no `dataSync`:** desde Android 15, los FGS `dataSync` tienen un límite de 6 h por cada 24 h; los scripts del Hub pueden correr indefinidamente. `specialUse` requiere declarar la propiedad `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE` en el manifiesto.

---

## 2. Gestión de Ejecución de Scripts (Chaquopy + Kotlin)
- **Pool de Hilos:** Kotlin administra un `ExecutorService` que invoca funciones Python dentro de Chaquopy.
  - Modo `concurrent`: Múltiples scripts I/O-bound comparten el intérprete en hilos distintos bajo el GIL.
  - Modo `exclusive`: Adquiere un `ReentrantLock` global que pausa o encola otros scripts mientras corre una tarea intensiva.
- **Cancelación y Hard-Kill:**
  - *Nivel 1 (Cooperativo):* `hub.is_cancelled()` cambia a `True`.
  - *Nivel 2 (Asincrónico):* Inyección de `KeyboardInterrupt` en el `thread_id` mediante `ctypes.pythonapi.PyThreadState_SetAsyncExc`.
  - *Nivel 3 (Proceso):* Si el script bloquea el GIL o supera el Hard Limit de RAM sin responder en 3 segundos, el Watchdog (en el proceso principal) mata `:python_worker` mediante `Process.killProcess(pid)` y relanza los scripts marcados con `restart_policy: "always"`. MQTT, MCP y KV no se ven afectados.
- **Dependencias Base Precompiladas en Gradle:**
  `requests`, `httpx`, `websockets`, `paho-mqtt`, `beautifulsoup4`, `lxml`, `pydantic`, `numpy`, `cryptography`, `pyyaml`, `python-dateutil`.

---

## 3. Motor de Telemetría, Temperatura y Consumo Proporcional
Cada **5 segundos**, el Watchdog nativo recolecta:
- **RAM física real (`PSS`):** Mediante `Debug.MemoryInfo().totalPss` en `:python_worker` y `ActivityManager.getProcessMemoryInfo()` por proceso.
- **Temperatura y Corriente de Batería:** Mediante `Intent.ACTION_BATTERY_CHANGED` (`EXTRA_TEMPERATURE`) y `BatteryManager.BATTERY_PROPERTY_CURRENT_NOW` (en microamperios).
- **Cálculo de Consumo Proporcional Anormal:**
  1. El Hub mantiene una **Línea Base (`baseline_ma`)** calibrada cuando no hay scripts ni mini-apps activas (promedio móvil exponencial en reposo).
  2. Con módulos activos, calcula el ratio: `ratio = current_ma / baseline_ma`.
  3. Cada módulo puede definir su propio umbral `(max_temp_c, max_power_ratio)` o heredar el global de `Perfil`. Si se supera el umbral durante más de `grace_period_sec` (default `60s`), se dispara una alerta y se aplica la acción configurada (`warn`, `throttle`, `stop`).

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
- **Runtime WebAssembly (WAMR/Wasmtime) opcional:** Soporte para módulos compilados con aislamiento estricto de memoria lineal y *fuel metering* de instrucciones.
