import json
import time

import hub

count = 0
fail_at = hub.args.get("fail_at")

while not hub.is_cancelled():
    count += 1
    print("tick #{}".format(count))
    if fail_at is not None and count == int(fail_at):
        raise RuntimeError("falla intencional solicitada en tick #{}".format(count))
    if count % 5 == 0:
        telemetry = hub.telemetry()
        hub.log("DATA", json.dumps({"count": count, "telemetry": telemetry}, separators=(",", ":")))
    time.sleep(1)
