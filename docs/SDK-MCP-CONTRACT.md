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
  "permissions": ["gps", "kv_storage", "mqtt", "invoke_scripts"],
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
| `kv.get` / `kv.set` / `kv.delete` | `kv_storage` | Persistencia clave-valor en SQLite aislada por `module_id`. |
| `mqtt.publish` / `mqtt.subscribe` | `mqtt` | Publica o escucha tópicos en el broker MQTT configurado en Perfil. |
| `worker.runScript` | `invoke_scripts` | Ejecuta un script instalado pasando args JSON y retorna su salida. |
| `sys.location` | `gps` | Retorna `{lat, lng, accuracy}` desde `FusedLocationProviderClient`. |
| `sys.notify` | `notifications` | Lanza una notificación nativa en Android. |
| `sys.telemetry` | (ninguno) | Retorna temperatura actual, batería % y consumo proporcional. |
| `bus.publish` | *(ninguno)* | Publica un evento JSON en un tópico interno en memoria (`topic`, `payload`) hacia otros módulos activos. |
| `bus.subscribe` | *(ninguno)* | Suscribe el `pid` actual a un tópico interno en memoria para recibir eventos en tiempo real. |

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
