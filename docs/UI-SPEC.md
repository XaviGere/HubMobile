# UI-SPEC.md — Especificación Normativa de Interfaz y Experiencia de Usuario

> **AVISO DE AUTORIDAD:** Este documento es la **fuente máxima de verdad** para el diseño, estructura, navegación e interacciones de la aplicación. Cualquier skill, librería o sugerencia externa que colisione con este documento queda subordinada y debe adaptarse a estas reglas.

---

## 1. Sistema Visual y Tema
- **Estética base:** Dark Slate & Zinc (`#0F1115` fondo base, `#181B20` tarjetas/superficies elevadas, `#242933` bordes y contenedores secundarios), tipografía sans-serif limpia para UI y monoespaciada (`JetBrains Mono` / `Roboto Mono`) para logs, métricas y versiones.
- **Soporte de temas:** Modo Oscuro (activo por defecto), Modo Claro y Automático según sistema (configurable exclusivamente en la pestaña `Perfil`).
- **Colores semánticos de estado:**
  - `RUNNING` / `ONLINE` / `VERIFIED`: Verde esmeralda (`#22C55E`).
  - `IDLE` / `INSTALLED`: Gris neutro (`#64748B`).
  - `WARN` / `THROTTLED`: Ámbar (`#F59E0B`).
  - `CRASHED` / `ERROR` / `KILL`: Rojo coral (`#EF4444`).

---

## 2. Arquitectura de Navegación Principal
Barra de navegación inferior fija (`NavigationBar` Material 3) con **exactamente 4 pestañas** en el siguiente orden:
1. **`Apps`** (Launcher de Mini-Apps)
2. **`Scripts`** (Centro de Mando de Procesos)
3. **`Store`** (Catálogo Modular)
4. **`Perfil`** (Configuración Global, MCP, MQTT y Umbrales)

**Prohibición explícita:** No mezclar Mini-Apps y Scripts en la misma grilla ni reemplazar la barra inferior de 4 pestañas por un menú hamburguesa/drawer.

---

## 3. Especificación por Pantalla

### 3.1. Pestaña `Apps` (Launcher Limpio)
- **Header:** Título `"Modular Hub"` a la izquierda; píldora compacta de estado global a la derecha (`Batería % • Estado Worker/Temperatura`).
- **Cuerpo:** Grilla limpia de 3 columnas con iconos redondeados (*squircle*) y nombre debajo de cada Mini-App instalada. Sin botones de Play/Stop ni indicadores técnicos en la grilla principal.
- **Interacciones obligatorias:**
  - **Tap corto (Click):** Abre la Mini-App a pantalla completa dentro de su `WebView` aislado. Incluye gesto/botón de retorno al Hub sin cerrar la sesión si la app permite segundo plano.
  - **Pulsación larga (Long-press):** Abre un *Modal Bottom Sheet* de **Detalles de Mini-App** que muestra:
    - Nombre, versión instalada, descripción y hash SHA-256.
    - Consumo actual de RAM (del WebView si está activo) y almacenamiento ocupado (SQLite + archivos locales).
    - **Umbrales térmicos y de consumo propios de esta Mini-App** (override sobre el umbral global: temperatura máxima °C y límite de consumo proporcional sobre baseline).
    - Permisos concedidos (GPS, Red, MQTT, Invocar Scripts).
    - Acciones: *Limpiar caché*, *Restablecer datos* y *Desinstalar*. La acción *Desinstalar* abre el diálogo común de confirmación (`¿Desinstalar <nombre>?`) con el checkbox `Borrar también los datos guardados` desmarcado por defecto y aviso de que los datos borrados no se pueden recuperar.

### 3.2. Pestaña `Scripts` (Centro de Mando y Telemetría General)
- **Panel Superior de Telemetría General (Colapsable/Expandible):**
  - **Vista compacta (siempre visible):** Estado del Foreground Service (`Activo`/`Detenido`), RAM total usada vs. límite (`ej. 142 / 400 MB`), temperatura de batería (`ej. 36.2 °C`), consumo energético actual vs. línea base (`ej. +12% sobre normal`) y botón rojo de emergencia **`Kill All`**.
  - **Vista expandida (al tocar el panel resumen):** Desglose general de recursos por módulo activo: tabla/barras comparativas mostrando cuánto consume cada script y mini-app activa (MB de RAM, hilos activos, tiempo de CPU acumulado, reinicios e impacto térmico relativo).
- **Lista de Tarjetas de Scripts:**
  - Cada tarjeta muestra: Badge de estado (`RUNNING`, `IDLE`, `CRASHED` + contador de reintentos), nombre del script, tiempo activo (*uptime*), RAM individual y **3 botones de acción rápida** a la derecha: `Play` (Iniciar), `Stop` (Detener) y `Logs` (ir directo a consola).
- **Interacciones obligatorias:**
  - **Tap en botones rápidos (`Play`, `Stop`, `Logs`):** Ejecuta la acción inmediata sin abrir pantallas intermedias (excepto `Logs`, que abre la vista de detalle directamente en la sub-pestaña `Consola`).
  - **Tap en el cuerpo de la tarjeta del Script:** Abre la pantalla de **Detalle del Script**.

### 3.3. Pantalla de Detalle de Script (3 Sub-pestañas)
Header superior con flecha atrás, nombre del script y badge de estado. Debajo, selector segmentado de 3 vistas y barra inferior fija con botones `Detener/Iniciar`, `Reiniciar` y `Exportar Log`:
1. **`Consola`:** Terminal negra con texto monoespaciado en tiempo real (`stdout`/`stderr`), chips de filtro (`ALL`, `INFO`, `WARN`, `ERR`, `DATA`) y switch de `Auto-scroll`.
2. **`Telemetría`:**
   - Resumen descriptivo de qué hace el script (extraído de su `manifest.json`).
   - Tarjetas métricas: RAM usada (con gráfico *sparkline*), Temperatura / Consumo proporcional (`+X% sobre consumo base`), Hilos activos (`ThreadPool` o `Exclusivo`) y Contador de reinicios.
   - Lista de variables de entorno (`ENV`) activas (valores sensibles enmascarados) y permisos concedidos.
3. **`Config` (Parámetros de Ejecución y Umbrales Individuales):**
   - Modo de ejecución (`Concurrente` vs. `Exclusivo`).
   - Política de reinicio (`no`, `on-failure`, `always`) y máximo de reintentos.
   - Switch `WakeLock` (mantener CPU despierta con pantalla apagada) y prioridad de hilo (`Background` vs. `Default`).
   - **Umbrales individuales del script:** Límite de RAM (MB), Temperatura máxima de batería (°C) y Multiplicador máximo de consumo energético sobre línea base (con opción `"Usar umbral global"` por defecto).

### 3.4. Pestaña `Store` (Catálogo Modular)
- **Filtros superiores:** Píldoras `Todos`, `Mini-Apps`, `Scripts` + indicador de estado del repositorio (`ONLINE` / `OFFLINE CACHE`).
- **Tarjetas de paquetes:** Nombre, versión disponible vs. instalada, tipo (`APP` / `SCRIPT`), tamaño de descarga, badge `SHA256: Verificado` y botón contextual (`Instalar`, `Actualizar` o `Instalado`). Las tarjetas de paquetes instalados (apps y scripts) incluyen además una acción `Desinstalar`, que usa el mismo diálogo común de confirmación con borrado opcional de datos definido en §3.1.

### 3.5. Pestaña `Perfil` (Configuración Global del Hub)
Organizada en secciones limpias con tarjetas de ajustes:
1. **Actualizaciones del Hub:**
   - Tarjeta con build instalado, botón `Buscar actualización` y, cuando exista una versión nueva, botón `Descargar e instalar (X MB)`.
   - Durante la descarga se muestra una barra de progreso; los errores de verificación, permisos de instalación o firma se muestran como texto accionable dentro de la tarjeta.
   - Al abrir la app se comprueba una vez en segundo plano; si hay actualización disponible aparece un `SnackBar` `Hay una versión nueva del Hub` con acción `Ver` que navega a esta pestaña.
2. **Servidor MCP (Conexión con IA):**
   - Switch Maestro `Servidor MCP Activo` (muestra IP local y puerto, ej. `192.168.1.45:3001/mcp`).
   - Gestión de `Bearer Token` (botón copiar y botón regenerar token).
   - Switch `Puente MCP sobre MQTT` (permite que la IA opere el Hub fuera de la red local).
   - Control de permisos de IA (permitir/bloquear ejecución de scripts, lectura de KV o publicación MQTT).
3. **Conexión MQTT Global (ESP32 / IoT):**
   - Configuración de Host, Puerto, TLS, Usuario/Contraseña y Client ID persistente. Indicador de estado de conexión en vivo.
4. **Umbrales Globales de Seguridad (Térmico, Batería y RAM):**
   - Switch `Mantener Hub activo en segundo plano` (por defecto **apagado**), con texto de ayuda: `Sólo hace falta para MQTT/MCP o automatizaciones; apagado ahorra batería`.
   - Botón **`Apagar Hub`** con diálogo de confirmación: detiene todos los scripts, cierra las mini-apps abiertas y apaga el servicio en segundo plano (ver `docs/ARCHITECTURE.md` §1.1). La notificación del servicio ofrece la misma acción sin confirmación.
   - Techo global de RAM para `:python_worker` (MB).
   - Temperatura máxima global de batería (ej. `42 °C`) y acción automática (`Alertar`, `Reducir prioridad`, `Pausar no críticos`).
   - Umbral global de consumo energético anormal (ej. `> 2.5x consumo base` sostenido por `60s`) y botón para calibrar línea base en reposo.
   - Acceso directo a exención de optimización de batería de Android (*Doze Mode*).
5. **Apariencia y Almacenamiento:**
   - Selector de tema (`Oscuro`, `Claro`, `Sistema`).
   - Uso total de almacenamiento por módulos y botón de limpieza de logs antiguos.
