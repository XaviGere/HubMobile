# SDK-MCP-CONTRACT.md — Contratos de Paquetes, Puente Interno y MCP

## 1. Estructura del Paquete Instalable (`.zip`)
Todo módulo publicado en el catálogo remoto (`catalog.json`) debe respetar esta estructura interna:

```text
modulo.zip
├── manifest.json       # Metadatos, permisos, umbrales y herramientas MCP opcionales
├── icon.png            # Icono 256x256 px (PNG)
└── src/
    ├── index.html      # Entrypoint obligatorio si type == "app"
    └── main.py         # Entrypoint obligatorio si type == "script"
```

### Reglas de identificadores
- `id` del módulo: `^[a-z][a-z0-9_]{1,23}$`, sin `__` (doble guion bajo, reservado como separador MCP).
- `mcp_tools[].name`: `^[a-z][a-z0-9_]{1,31}$`, sin `__`.
- El instalador rechaza el paquete si no cumple estas reglas (garantiza que `mod__<id>__<tool>` entre en el límite de 64 caracteres que imponen la mayoría de los clientes MCP/LLM).

### Esquema de `manifest.json`

```json
{
  "id": "mapa_comercios",
  "name": "Mapa Comercios",
  "type": "app",
  "version": "1.2.0",
  "description": "Prospección territorial y estado de visitas comerciales.",
  "entrypoint": "src/index.html",
  "permissions": ["gps", "kv_storage", "mqtt", "invoke_scripts", "network"],
  "network_hosts": ["tile.openstreetmap.org", "*.example.org"],
  "background": true,
  "thresholds": {
    "max_temp_c": 42.0,
    "max_power_ratio": 2.5,
    "max_ram_mb": 150
  },
  "mcp_tools": [
    {
      "name": "agregar_prospecto",
      "description": "Guarda un nuevo comercio en el mapa local",
      "inputSchema": {
        "type": "object",
        "properties": {
          "nombre": { "type": "string" },
          "lat": { "type": "number" },
          "lng": { "type": "number" },
          "estado": { "type": "string", "enum": ["pendiente", "visitado", "cliente"] }
        },
        "required": ["nombre", "lat", "lng"]
      }
    }
  ]
}
```

Campos opcionales de publicación local:
- `preinstall`: booleano. Cuando es `true`, el Hub instala automáticamente ese paquete en el primer arranque usando el mismo camino verificado SHA-256 que una instalación manual.
- `background`: booleano, sólo significativo en `type: "app"`. Cuando es `true`, el botón atrás de la Mini-App envía su tarea al segundo plano y mantiene viva la sesión WebView/`pid`; cuando es `false` o falta, atrás cierra la tarea con `finishAndRemoveTask()` y libera el `pid`.
- `network_hosts`: lista opcional de hasta 20 hostnames exactos, sin esquema ni puerto. El único comodín permitido es el prefijo `*.` para subdominios (por ejemplo `*.example.org`). Sólo tiene efecto en Mini-Apps que además declaran el permiso `network`.

El catálogo local empaquetado (`assets/catalog/catalog.json`) es un objeto JSON con `schema_version` y `packages`. Cada entrada de `packages` contiene `id`, `name`, `type`, `version`, `description`, `size_bytes`, `sha256` (hash del `.zip` completo), `file` (ruta relativa del `.zip`) y `preinstall`.

---

## 2. Protocolo Puente Interno (HubBridge JSON-RPC 2.0)
Tanto `window.Hub` (inyectado en WebViews) como el módulo `hub` (inyectado en Chaquopy) envían mensajes JSON-RPC 2.0 al orquestador Kotlin.

### Formato de Mensaje

```json
{
  "jsonrpc": "2.0",
  "id": "uuid-v4",
  "method": "kv.set",
  "params": {
    "key": "comercios_rosario",
    "value": [{"id": 1, "nombre": "Almacén Central", "estado": "pendiente"}]
  }
}
```

> **Nota:** El puente nativo adjunta internamente el `pid` de la sesión origen en cada invocación hacia `SyscallDispatcher`. El `namespace` de almacenamiento y los permisos se resuelven desde el `pid`, impidiendo que un módulo falsifique su identidad o acceda a recursos no declarados.

### Métodos Estándar del SDK

| Método | Permiso Requerido | Descripción |
|---|---|---|
| `kv.get` / `kv.set` / `kv.delete` / `kv.list` | `kv_storage` | Persistencia clave-valor en SQLite aislada por `module_id`. `kv.get` devuelve el valor o `null`; `kv.set` devuelve `true`; `kv.delete` devuelve si la clave existía; `kv.list` devuelve la lista ordenada de claves. |
| `mqtt.publish` / `mqtt.subscribe` | `mqtt` | Publica o escucha tópicos en el broker MQTT configurado en Perfil. |
| `worker.runScript` | `invoke_scripts` | Ejecuta un script instalado pasando args JSON y retorna `{pid}`; el estado del proceso se publica en el bus interno en `sys.script.<pid>.state` con `{pid, state, detail}`. |
| `sys.location` | `gps` | Retorna `{lat, lng, accuracy}` usando `android.location.LocationManager` (sin Google Play Services). Usa la última ubicación conocida reciente (< 2 min) o una actualización única GPS/NETWORK con timeout de 15 s. |
| `sys.notify` | `notifications` | Lanza una notificación nativa en Android. |
| `sys.telemetry` | (ninguno) | Retorna temperatura actual, batería % y consumo proporcional. |
| `bus.publish` | *(ninguno)* | Publica un evento JSON en un tópico interno en memoria (`topic`, `payload`) hacia otros módulos activos. |
| `bus.subscribe` | *(ninguno)* | Suscribe el `pid` actual a un tópico interno en memoria para recibir eventos en tiempo real. |

El `module_id` del KV siempre se deriva del `pid` autenticado por el puente. Si `params` contiene `module_id`, la llamada se rechaza con `-32602`; otros campos desconocidos se ignoran. Las claves KV tienen entre 1 y 128 caracteres y cada valor serializado como JSON está limitado a 256 KB.

`bus` se acepta como permiso declarativo en `manifest.json` para compatibilidad futura, pero en la v1 los métodos `bus.publish` y `bus.subscribe` no lo exigen.

La primera vez que una Mini-App con permiso `gps` invoca `sys.location`, `MiniAppActivity` solicita el permiso Android de ubicación en runtime. Si el usuario lo niega, o si un script llama al método sin que el permiso Android ya esté concedido, el orquestador responde `-32001` con mensaje `location permission denied by user`; el servicio nunca muestra prompts en nombre de scripts. El shim expone `Hub.sys.location()` en Mini-Apps y `hub.sys.location()` en Python.

La red de las Mini-Apps está mediada por origen y por allowlist: sin permiso `network`, todo subrecurso externo se bloquea. Con `network`, los subrecursos externos sólo pasan si son `https` y su host coincide exactamente con `network_hosts` (o con un subdominio cuando la entrada empieza con `*.`); `http` se bloquea siempre y los bloqueos se registran únicamente con el host, sin query ni credenciales. Las URLs permitidas no se interceptan ni modifican, por lo que `fetch`/CORS se comportan como en un WebView normal. La navegación top-level fuera del origen propio sigue abriéndose en el navegador del sistema únicamente cuando el módulo declara `network`.

---

## 3. Contrato del Servidor MCP Embebido
El servidor MCP del Hub implementa la especificación estándar Model Context Protocol (JSON-RPC 2.0) con autenticación obligatoria (`Authorization: Bearer <HUB_MCP_TOKEN>`).

### Convención de nombres de herramientas (normativa)
Los nombres usan solo `[a-zA-Z0-9_]` (sin puntos), porque muchos clientes LLM rechazan herramientas con `.` en el nombre:
- **Herramientas del sistema:** prefijo `hub_` (lista cerrada, abajo).
- **Herramientas de módulos:** `mod__<module_id>__<tool_name>` (ej. `mod__mapa_comercios__agregar_prospecto`). Aplica igual a Mini-Apps y Scripts; el tipo del módulo se consulta en `hub://modules/installed`.

### Recursos (`resources/list` y `resources/read`)
- `hub://telemetry/summary`: JSON con métricas globales y desglose por script/app activa (RAM, temperatura, ratio de consumo energético, uptime).
- `hub://modules/installed`: Lista de Mini-Apps y Scripts instalados con sus estados y manifiestos.
- `hub://logs/{script_id}/tail?lines=100`: Últimas N líneas de log del script especificado.

### Herramientas (`tools/list` y `tools/call`)
- **`hub_control_script`**
  - Params: `{"script_id": "string", "action": "start | stop | restart", "args": {}}`
  - Efecto: Controla el ciclo de vida del script en `:python_worker`.
- **`hub_module_kv`**
  - Params: `{"module_id": "string", "action": "get | set | list", "key": "string", "value": "any"}`
  - Efecto: Lee o actualiza datos persistentes de una Mini-App o Script (sujeto a permisos en Perfil).
- **`hub_mqtt_publish`**
  - Params: `{"topic": "string", "payload": "string", "qos": 0}`
  - Efecto: Envía comandos hacia dispositivos ESP32 conectados al broker.
- **Herramientas Dinámicas (`mod__<module_id>__<tool_name>`)**
  - Expuestas automáticamente desde el campo `mcp_tools` del `manifest.json` de cada módulo instalado.

---

## 4. Contratos de Capacidades Avanzadas (Roadmap — ver `docs/ARCHITECTURE.md` §7 y §8)

> Estos contratos fijan los nombres desde ahora para que nada choque más adelante. Hasta que cada sub-sistema se implemente, el `SyscallDispatcher` responde `-32601` (pero sigue chequeando el permiso primero: sin permiso → `-32001`).

### 4.1. Permisos nuevos

| Permiso | Riesgo | Notas |
|---|---|---|
| `ui_automation` | **Alto** | Lee y controla otras apps. Requiere activación manual en Ajustes → Accesibilidad. No se concede a scripts en el intérprete compartido (ver ARCHITECTURE §7). |
| `headless_browser` | Medio | Máx. 2 WebViews off-screen simultáneos por defecto. |
| `local_ai` | **Alto** (recursos) | Puede ocupar 2–3 GB de RAM; sujeto al Watchdog térmico. |
| `widgets` | Bajo | Actualiza widgets de pantalla de inicio. |
| `network` | Medio | En Mini-Apps habilita subrecursos `https` limitados por `network_hosts` y navegación externa al navegador del sistema. En scripts Python sigue siendo declarativo en v1 (Python abre sockets sin mediación). Uso sólo en redes propias o autorizadas. |

### 4.2. Métodos nuevos del SDK

| Método | Permiso | Descripción |
|---|---|---|
| `ui.findText` | `ui_automation` | `{text, package?}` → lista de nodos `{node_id, text, bounds, package}`. |
| `ui.clickNode` | `ui_automation` | `{node_id}` → hace clic (`performAction`) en el nodo. |
| `ui.tap` / `ui.swipe` | `ui_automation` | `{x, y}` / `{x1, y1, x2, y2, duration_ms}` → gesto (`dispatchGesture`). |
| `browser.open` | `headless_browser` | `{url, user_agent?: "mobile" \| "desktop"}` → `{page_id}`. Sesión y cookies aisladas por `pid`. |
| `browser.eval` | `headless_browser` | `{page_id, script}` → resultado de `evaluateJavascript`. |
| `browser.waitFor` / `browser.fill` / `browser.click` | `headless_browser` | `{page_id, selector, value?, timeout_ms?}`. |
| `browser.dom` / `browser.close` | `headless_browser` | `{page_id}` → HTML renderizado / libera la instancia. |
| `ai.infer` | `local_ai` | `{model_id, prompt, allow_tools?: bool, max_tokens?}` → `{text, tool_calls[]}`. Con `allow_tools`, el modelo puede invocar `mcp_tools` de otros módulos habilitados en `Perfil` (cada una corre con el `pid` de su módulo). |
| `ai.classifyImage` | `local_ai` | `{model_id, image_path}` → etiquetas con score. `image_path` debe estar dentro del sandbox del módulo. |
| `widget.update` | `widgets` | `{widget_id, data}` → guarda el snapshot y refresca el widget. |

En Python: `hub.ui.find_text(...)`, `hub.browser.open(...)` (devuelve un objeto `page` con `fill/click/dom/close`), `hub.ai.infer(...)`, `hub.widget.update(...)`. En JS: `Hub.ui.findText(...)`, etc.

### 4.3. Campos nuevos de `manifest.json`

```json
{
  "type": "script",
  "target": "auto",
  "triggers": [
    { "type": "daily", "at": "07:00" },
    { "type": "interval", "minutes": 30 }
  ],
  "widgets": [
    { "id": "noticias", "title": "Noticias de la mañana", "size": "4x2" }
  ],
  "ui_automation": { "packageNames": ["com.example.app"] }
}
```

- `type`: se suma `"model"` para modelos de IA descargables desde la `Store` (sin `entrypoint`; con `model_format`: `"litertlm"` | `"tflite"`, `size_mb` y `min_ram_gb`).
- `target`: `"local"` (default) | `"remote_pc"` | `"auto"` — ver ARCHITECTURE §8.
- `triggers`: ejecuciones programadas vía `WorkManager` (hora aproximada por Doze).
- `widgets`: widgets que el módulo puede actualizar con `widget.update`.
- `ui_automation.packageNames`: lista blanca de apps que el módulo puede controlar; vacía o ausente = ninguna.

### 4.4. Protocolo de delegación a PC (`hub/<device_id>/jobs/*`)

- **Request** (`jobs/req`): `{"job_id", "pid", "module_id", "version", "sha256", "args", "token"}` — **nunca** incluye código.
- **Log** (`jobs/log`): `{"job_id", "pid", "level", "ts", "msg"}`.
- **Response** (`jobs/res`): `{"job_id", "pid", "state": "STOPPED" | "CRASHED", "detail"}`.
- **Syscall remota:** la PC reenvía las llamadas `hub.*` del script como el mismo JSON-RPC 2.0 del §2 por `jobs/syscall`, y el teléfono responde tras pasar por el `SyscallDispatcher`.
- **Heartbeat** (`hub/<device_id>/pc/heartbeat`): `{"worker_id", "ts", "modules": [{"id", "version", "sha256"}]}`; `target: "auto"` usa la PC sólo si el último heartbeat tiene < 500 ms de latencia y el módulo está con la misma versión y SHA-256.
