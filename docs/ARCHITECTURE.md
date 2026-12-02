# ARCHITECTURE.md — Arquitectura Técnica del Sistema

## 1. Topología de Procesos Android
El Hub opera bajo un esquema multiproceso para garantizar aislamiento de fallos, medición real de memoria y supervivencia en segundo plano:

1. **Proceso Principal (`com.modularhub.app`):**
   - Aloja el motor de Flutter (UI de las 4 pestañas) y los `WebView` aislados de las Mini-Apps.
   - Se comunica con el worker mediante IPC/AIDL o intents locales encapsulados tras `MethodChannel` y `EventChannel`.
2. **Proceso Worker (`com.modularhub.app:python_worker`):**
   - Aloja el `HubCoreService` (`ForegroundService` con `foregroundServiceType="dataSync|connectedDevice"`).
   - Ejecuta el intérprete CPython embebido vía **Chaquopy** (ARM64).
   - Ejecuta el **Cliente MQTT nativo** (Eclipse Paho Android / HiveMQ MQTT Client) compartido por todo el sistema.
   - Ejecuta el **Servidor MCP embebido** (Ktor CIO HTTP/SSE) para atender peticiones de agentes IA externos.
   - Ejecuta el **Watchdog de Telemetría, RAM y Temperatura**.

---

## 2. Gestión de Ejecución de Scripts (Chaquopy + Kotlin)
- **Pool de Hilos:** Kotlin administra un `ExecutorService` que invoca funciones Python dentro de Chaquopy.
  - Modo `concurrent`: Múltiples scripts I/O-bound comparten el intérprete en hilos distintos bajo el GIL.
  - Modo `exclusive`: Adquiere un `ReentrantLock` global que pausa o encola otros scripts mientras corre una tarea intensiva.
- **Cancelación y Hard-Kill:**
  - *Nivel 1 (Cooperativo):* `hub.is_cancelled()` cambia a `True`.
  - *Nivel 2 (Asincrónico):* Inyección de `KeyboardInterrupt` en el `thread_id` mediante `ctypes.pythonapi.PyThreadState_SetAsyncExc`.
  - *Nivel 3 (Proceso):* Si el script bloquea el GIL o supera el Hard Limit de RAM sin responder en 3 segundos, Kotlin reinicia `:python_worker` mediante `Process.killProcess()` y relanza los scripts marcados con `restart_policy: "always"`.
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
  - Tanto las Mini-Apps (`hub.net.mqttPublish`) como los Scripts (`hub.mqtt.publish`) y la IA externa (vía MCP) comparten la misma conexión persistente del Hub, evitando múltiples sockets abiertos y ahorrando batería.

---

## 5. Servidor MCP Embebido del Hub (Gateway Único)
- **Alcance:** Un único servidor MCP corre en el Hub y actúa como agregador dinámico.
- **Registro dinámico de herramientas:**
  - Herramientas base del sistema: `hub.telemetry.summary`, `hub.scripts.list`, `hub.scripts.control`, `hub.logs.tail`, `hub.kv.read`, `hub.kv.write`, `hub.mqtt.publish`.
  - Herramientas de módulos: Al instalar una Mini-App o Script que declare `"mcp_tools"` en su `manifest.json`, el Hub las registra automáticamente bajo el prefijo `mod.<module_id>.<tool_name>` y enruta las llamadas de la IA hacia el script o handler correspondiente.
- **Transporte Dual:**
  1. **LAN:** HTTP/SSE local en `http://<IP_LOCAL>:<PUERTO>/mcp` protegido por `Authorization: Bearer <TOKEN>`.
  2. **Remoto (opcional):** Suscripción al tópico MQTT `hub/<device_id>/mcp/req` y respuesta en `hub/<device_id>/mcp/res` con el mismo payload JSON-RPC 2.0, permitiendo que un cliente MCP remoto opere el teléfono sin abrir puertos.
