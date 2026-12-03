import json
import time

import hub

stored_count = hub.kv.get("count", 0)
try:
    count = int(stored_count or 0)
except (TypeError, ValueError):
    count = 0
fail_at = hub.args.get("fail_at")

hub.log("INFO", "contador inicial cargado desde KV: {}".format(count))

while not hub.is_cancelled():
    count += 1
    hub.kv.set("count", count)
    print("tick #{}".format(count))
    if fail_at is not None and count == int(fail_at):
        raise RuntimeError("falla intencional solicitada en tick #{}".format(count))
    if count % 5 == 0:
        telemetry = hub.telemetry()
        hub.log("DATA", json.dumps({"count": count, "telemetry": telemetry}, separators=(",", ":")))
    time.sleep(1)
