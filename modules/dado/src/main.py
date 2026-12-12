# -*- coding: utf-8 -*-
import random
import time

import hub

MAX_HISTORIAL = 20
INTERVALO_SEGUNDOS = 2

total = hub.kv.get("total", 0)
try:
    total = int(total or 0)
except (TypeError, ValueError):
    total = 0

historial = hub.kv.get("historial", [])
if not isinstance(historial, list):
    historial = []

hub.log("INFO", "dado iniciado con {} tiradas previas".format(total))

while not hub.is_cancelled():
    valor = random.randint(1, 6)
    total += 1
    historial = (historial + [valor])[-MAX_HISTORIAL:]
    hub.kv.set("total", total)
    hub.kv.set("historial", historial)
    print("🎲 sacaste {}".format(valor))
    hub.bus.publish("dado.tirada", {"valor": valor, "total": total})
    time.sleep(INTERVALO_SEGUNDOS)

hub.log("INFO", "dado detenido con {} tiradas totales".format(total))
