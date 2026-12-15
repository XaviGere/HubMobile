import ctypes
import json
import os
import runpy
import sys
import threading
import time
import traceback
import types
import uuid

_core = None
_state_lock = threading.RLock()
_write_lock = threading.RLock()
_core_error_lock = threading.RLock()
_thread_local = threading.local()
_threads = {}
_cancelled = {}
_args_by_pid = {}
_reported_core_errors = set()
_original_stdout = sys.stdout
_original_stderr = sys.stderr


class _ExecutionGate:
    """Lock global del worker para el modo exclusivo (ARCHITECTURE §2).
    Un script exclusivo espera a que no haya ningún otro script corriendo y,
    mientras corre, los demás arranques (concurrentes o exclusivos) se encolan.
    Los exclusivos en espera tienen preferencia para evitar inanición.
    """

    def __init__(self):
        self.cond = threading.Condition()
        self.running = 0
        self.exclusive_running = False
        self.exclusive_waiting = 0

    def acquire(self, exclusive):
        with self.cond:
            if exclusive:
                self.exclusive_waiting += 1
                try:
                    while self.running > 0 or self.exclusive_running:
                        self.cond.wait()
                finally:
                    self.exclusive_waiting -= 1
                self.exclusive_running = True
            else:
                while self.exclusive_running or self.exclusive_waiting > 0:
                    self.cond.wait()
            self.running += 1

    def release(self, exclusive):
        with self.cond:
            self.running -= 1
            if exclusive:
                self.exclusive_running = False
            self.cond.notify_all()


_gate = _ExecutionGate()
_config_by_pid = {}

def _apply_thread_priority(background):
    """Prioridad de hilo Background (nice +10) vía setpriority del kernel.
    Linux/Android trata PRIO_PROCESS por TID para hilos individuales."""
    if not background:
        return
    try:
        os.setpriority(os.PRIO_PROCESS, threading.get_native_id(), 10)
    except Exception as exc:
        msg = "hub_runtime: no se pudo aplicar prioridad Background ({}: {})".format(
            type(exc).__name__, exc
        )
        pid = getattr(_thread_local, "pid", None)
        if pid is not None:
            _emit_log(pid, "WARN", msg)
        else:
            try:
                _original_stderr.write("WARN: {}\n".format(msg))
                _original_stderr.flush()
            except Exception:
                pass


def _now_ms():
    return int(time.time() * 1000)


def attach_core(core):
    global _core
    _core = core


def _report_core_error(operation, exc):
    error_type = type(exc).__name__
    with _core_error_lock:
        if error_type in _reported_core_errors:
            return
        _reported_core_errors.add(error_type)
    try:
        _original_stderr.write(
            "hub_runtime: core call {} failed ({}: {})\n".format(operation, error_type, exc)
        )
        _original_stderr.flush()
    except Exception:
        pass


def _emit_log(pid, level, msg):
    core = _core
    if core is None:
        return
    try:
        core.onLog(pid, level, _now_ms(), str(msg))
    except Exception as exc:
        _report_core_error("onLog", exc)


def _emit_state(pid, state, detail=""):
    core = _core
    if core is None:
        return
    try:
        core.onState(pid, state, detail or "")
    except Exception as exc:
        _report_core_error("onState", exc)


class _ThreadAwareWriter:
    def __init__(self, level, fallback):
        self.level = level
        self.fallback = fallback
        self.buffers = {}
        self.encoding = getattr(fallback, "encoding", "utf-8")
        self.errors = getattr(fallback, "errors", "replace")

    def isatty(self):
        return False

    def write(self, text):
        if not isinstance(text, str):
            text = str(text)
        if not text:
            return 0
        pid = getattr(_thread_local, "pid", None)
        if pid is None:
            self.fallback.write(text)
            return len(text)

        ident = threading.get_ident()
        lines = []
        with _write_lock:
            pending = self.buffers.get(ident, "") + text
            while "\n" in pending:
                line, pending = pending.split("\n", 1)
                if line.endswith("\r"):
                    line = line[:-1]
                if line:
                    lines.append(line)
            self.buffers[ident] = pending
        for line in lines:
            _emit_log(pid, self.level, line)
        return len(text)

    def writelines(self, lines):
        for line in lines:
            self.write(line)

    def flush(self):
        pid = getattr(_thread_local, "pid", None)
        if pid is None:
            try:
                self.fallback.flush()
            except Exception:
                pass
            return
        ident = threading.get_ident()
        pending = ""
        with _write_lock:
            pending = self.buffers.pop(ident, "")
        if pending:
            _emit_log(pid, self.level, pending.rstrip("\r"))

    def discard_thread(self):
        ident = threading.get_ident()
        with _write_lock:
            self.buffers.pop(ident, None)


_stdout_proxy = sys.stdout if isinstance(sys.stdout, _ThreadAwareWriter) else _ThreadAwareWriter("INFO", _original_stdout)
_stderr_proxy = sys.stderr if isinstance(sys.stderr, _ThreadAwareWriter) else _ThreadAwareWriter("ERROR", _original_stderr)
sys.stdout = _stdout_proxy
sys.stderr = _stderr_proxy


def _current_pid():
    pid = getattr(_thread_local, "pid", None)
    if pid is None:
        raise RuntimeError("hub is only available inside a running hub script")
    return pid


def _is_cancelled():
    pid = _current_pid()
    with _state_lock:
        return bool(_cancelled.get(pid, False))


def _log(level, msg):
    normalized = str(level).upper()
    if normalized not in {"INFO", "WARN", "ERROR", "DATA"}:
        raise ValueError("level must be INFO, WARN, ERROR or DATA")
    _emit_log(_current_pid(), normalized, msg)


def _call(method, params=None):
    pid = _current_pid()
    core = _core
    if core is None:
        raise RuntimeError("hub core is not attached")
    request = {
        "jsonrpc": "2.0",
        "id": str(uuid.uuid4()),
        "method": method,
        "params": {} if params is None else params,
    }
    raw_response = core.syscall(pid, json.dumps(request, separators=(",", ":")))
    response = json.loads(raw_response)
    if "error" in response:
        error = response["error"]
        raise RuntimeError("{}: {}".format(error.get("code"), error.get("message")))
    return response.get("result")


def _telemetry():
    return _call("sys.telemetry", {})


class _BusFacade:
    def publish(self, topic, payload):
        return _call("bus.publish", {"topic": topic, "payload": payload})

    def subscribe(self, topic):
        return _call("bus.subscribe", {"topic": topic})


class _SystemFacade:
    def telemetry(self):
        return _call("sys.telemetry", {})

    def location(self):
        return _call("sys.location", {})

    def notify(self, title, body=""):
        return _call("sys.notify", {"title": title, "body": body})


class _KeyValueFacade:
    def get(self, key, default=None):
        value = _call("kv.get", {"key": key})
        return default if value is None else value

    def set(self, key, value):
        return _call("kv.set", {"key": key, "value": value})

    def delete(self, key):
        return _call("kv.delete", {"key": key})

    def list(self):
        return _call("kv.list", {})


def _hub_getattr(name):
    if name == "args":
        pid = _current_pid()
        with _state_lock:
            return dict(_args_by_pid.get(pid, {}))
    raise AttributeError(name)


hub = types.ModuleType("hub")
hub.is_cancelled = _is_cancelled
hub.log = _log
hub.call = _call
hub.telemetry = _telemetry
hub.sys = _SystemFacade()
hub.bus = _BusFacade()
hub.kv = _KeyValueFacade()
hub.__getattr__ = _hub_getattr
sys.modules["hub"] = hub


def run_script(pid, module_id, script_path, args_json, config_json="{}"):
    args = json.loads(args_json or "{}")
    if not isinstance(args, dict):
        raise ValueError("args_json must decode to an object")
    try:
        config = json.loads(config_json or "{}")
    except ValueError:
        config = {}
    if not isinstance(config, dict):
        config = {}
    pid = int(pid)
    with _state_lock:
        existing = _threads.get(pid)
        if existing is not None and existing.is_alive():
            raise RuntimeError("pid {} is already running".format(pid))
        _cancelled[pid] = False
        _args_by_pid[pid] = args
        _config_by_pid[pid] = {
            "exclusive": bool(config.get("exclusive", False)),
            "backgroundPriority": bool(config.get("backgroundPriority", True)),
        }
        thread = threading.Thread(
            target=_script_thread,
            args=(pid, str(module_id), str(script_path), args),
            name="hub-script-{}".format(pid),
            daemon=True,
        )
        _threads[pid] = thread
    thread.start()
    return pid


def cancel_script(pid):
    with _state_lock:
        if pid in _cancelled:
            _cancelled[pid] = True
            return True
    return False


def interrupt_script(pid):
    with _state_lock:
        thread = _threads.get(int(pid))
    if thread is None or not thread.is_alive() or thread.ident is None:
        return False
    result = ctypes.pythonapi.PyThreadState_SetAsyncExc(
        ctypes.c_long(thread.ident),
        ctypes.py_object(KeyboardInterrupt),
    )
    if result > 1:
        ctypes.pythonapi.PyThreadState_SetAsyncExc(ctypes.c_long(thread.ident), None)
        return False
    return result == 1


def _script_thread(pid, module_id, script_path, args):
    _thread_local.pid = pid
    _thread_local.module_id = module_id
    with _state_lock:
        config = dict(_config_by_pid.get(pid, {}))
    exclusive = bool(config.get("exclusive", False))
    _apply_thread_priority(bool(config.get("backgroundPriority", True)))
    _gate.acquire(exclusive)
    _emit_state(pid, "RUNNING", "")
    try:
        runpy.run_path(
            script_path,
            init_globals={"HUB_ARGS": args},
            run_name="__main__",
        )
    except KeyboardInterrupt:
        _flush_thread_output()
        _emit_log(pid, "WARN", "KeyboardInterrupt: script interrumpido")
        _emit_state(pid, "STOPPED", "interrupted")
    except BaseException:
        _flush_thread_output()
        lines = traceback.format_exc().rstrip().splitlines()
        for line in lines:
            _emit_log(pid, "ERROR", line)
        detail = lines[-1] if lines else "script crashed"
        _emit_state(pid, "CRASHED", detail)
    else:
        _flush_thread_output()
        _emit_state(pid, "STOPPED", "")
    finally:
        _gate.release(exclusive)
        _stdout_proxy.discard_thread()
        _stderr_proxy.discard_thread()
        with _state_lock:
            _cancelled.pop(pid, None)
            _args_by_pid.pop(pid, None)
            _config_by_pid.pop(pid, None)
            current = _threads.get(pid)
            if current is threading.current_thread():
                _threads.pop(pid, None)
        if hasattr(_thread_local, "pid"):
            del _thread_local.pid
        if hasattr(_thread_local, "module_id"):
            del _thread_local.module_id


def _flush_thread_output():
    try:
        sys.stdout.flush()
        sys.stderr.flush()
    except Exception:
        pass
