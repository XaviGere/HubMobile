# BACKLOG — Ideas pendientes (no normativo)

Ideas anotadas por el usuario para más adelante. No son especificación: antes de implementar una, se baja a `docs/` normativo.

## Módulos nuevos
- **Comparador de precios de supermercado:** buscar un producto en las webs de supermercados y comparar precios. Evaluar primero si conviene usar comparadores existentes (por ejemplo, Precios Claros u otros) en vez de scrapear: términos de uso, estabilidad, bloqueos anti-bot. Candidato natural para `headless_browser` (ARCHITECTURE §7) o ejecución en PC (§8).
- **Comparador de precios de productos digitales:** igual que el anterior, para tiendas de juegos, software y suscripciones. Revisar si hay APIs públicas antes de scrapear.

## Plataforma del Hub
- **Instalar desde URL / GitHub:** la Store recibe el link a un `.zip` o a una carpeta de un repo, descarga, valida `manifest.json`, muestra permisos y lo instala marcado "no verificado". Va junto con el catálogo remoto (Store `ONLINE`), que usa la misma descarga.
- **Modo desarrollador:** el Hub toma una carpeta de la PC (por USB/adb o por LAN) y recarga la mini-app o el script en el celu cada vez que se guarda un archivo, sin armar zips. Sólo con un switch explícito en Perfil.
- **Ver el tráfico del celu:** captura local con `VpnService` (como PCAPdroid): qué app habla con qué dominio, volumen por app, exportar a `.pcap`. Sólo el tráfico del propio celu; sin root no ve el de otros equipos.
- **Bloqueo de publicidad en el celu:** con el mismo `VpnService`, un DNS local con listas de bloqueo (como Blokada/RethinkDNS). Para toda la red de la casa no alcanza con el celu: ver Raspberry Pi.

## Red local (desde el celu, sin root)
- **Inventario de la red:** dispositivos conectados (ARP/mDNS/NSD, fabricante por MAC cuando Android lo permita), historial de quién apareció y cuándo, aviso de dispositivo nuevo.
- **Escaneo TCP básico:** puertos abiertos por equipo con TCP connect (no SYN), servicios comunes y banners.
- **Auditoría de Wi-Fi y Bluetooth:** redes cercanas, canal, intensidad, seguridad (WPA2/WPA3/abierta), dispositivos BLE.
- Todo sólo sobre redes y equipos propios o con autorización.

## Raspberry Pi / agente de PC (más adelante)
- **Agente de PC:** tareas preinstaladas y aprobadas en la PC/Raspberry Pi que el Hub lanza con parámetros y cuyos logs/resultados recibe en vivo (sin enviar código desde el celu). Conexión por USB (anclaje de red) o LAN.
- **Acceso remoto a la Pi desde fuera de casa:** por Tailscale (red privada, sin abrir puertos) o por MQTT en la nube (Fase 2). Nunca exponer la Pi abriendo puertos del router. La Pi actúa sobre la red donde está físicamente.
- **Pi-hole / AdGuard Home en la Raspberry Pi:** bloqueo de publicidad para toda la red, con un módulo del Hub como tablero (estadísticas, pausar bloqueo, listas).
- **Herramientas avanzadas de auditoría** (nmap completo, captura de paquetes, Wi-Fi en modo monitor con una placa USB compatible), manejadas desde el Hub vía el agente.

## Mapa Comercios
- Métricas de prospección: conversiones por estado, visitas por día, tasa de rechazo.
- Mapa de calor de prospectos y estados.
