#!/usr/bin/env python3
"""
Treadmill Chaser -- a local web dashboard that turns a treadmill into a race
track. It reads live speed/incline telemetry (POSTed by a reader app/device to
/api/treadmill/ingest), races you against virtual pacers and your own past runs,
records every workout to a local SQLite store, and optionally proxies a TIGHT,
allowlisted set of Home Assistant actions (lights / media) so you can drive the
room from the treadmill screen.

Everything is local and LAN-only. The Home Assistant token (if used) is read from
a local env file named in config.json and is NEVER sent to the browser or logged.
Only the entities/scripts named in config.json are reachable through the proxy.

All site-specific settings live in config.json (copy config.example.json). With no
config.json the app still boots in demo mode: telemetry + the chaser race work,
and the Home Assistant integration stays disabled until you configure it.
"""
import json, os, re, sqlite3, ssl, subprocess, sys, threading, time, urllib.request, urllib.error, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs
from contextlib import closing

HERE = os.path.dirname(os.path.abspath(__file__))

def _load_config():
    """config.json if present, else config.example.json, so the app boots from a
    fresh clone (in demo mode) with no setup."""
    for name in ("config.json", "config.example.json"):
        p = os.path.join(HERE, name)
        if os.path.exists(p):
            with open(p) as f:
                return json.load(f)
    return {}
CFG = _load_config()

PORT = int(CFG.get("port", 8099))
HA = (CFG.get("home_assistant") or {}).get("base_url", "http://127.0.0.1:8123")

# Live-telemetry session state, fed by a telemetry reader (any app/device) via
# POST /api/treadmill/ingest. Distance + elapsed are integrated here; the reader
# only sends raw kph/incline/mode. No PII — speed/incline only, LAN-only.
TREAD = {"last_ts": 0.0, "start_ts": 0.0, "dist_mi": 0.0, "active": False, "run_elapsed": 0,
         "state": "idle",        # idle | running | paused | finished  (workout state machine)
         "pause_until": 0.0,     # ts at which a pause auto-finishes
         "max_incline": 0.0,     # highest incline % reached this run
         "last_summary": None,   # finished-run summary dict, shown on the finish card
         # delta-compressed telemetry recorder: a checkpoint [elapsed_ms, cum_dist_m, speed_mps, incline_pct]
         # only when speed moves >=0.1 mph, incline >=0.5%, or 15 s pass with no change. Powers Past-Run chasers.
         "cps": [], "cp_sp": None, "cp_inc": None, "cp_ms": -100000}
PAUSE_SECONDS = 600             # 10-minute pause before a stopped run auto-finishes

# Belt actuation (start/stop/speed/incline from the screen) is intentionally NOT
# part of this project. The treadmill is driven by its own physical controls; this
# dashboard is a passive display + race + recorder. The only session actions are
# "finish" (finalize the summary now) and "dismiss" (clear the summary card) --
# neither moves the belt. See session_set().

HA_CFG = CFG.get("home_assistant") or {}

def load_token():
    """Read the HA long-lived token from $HA_TOKEN or the env file named in
    config.json (home_assistant.token_env_file). Returns None if not configured,
    in which case the Home Assistant proxy stays disabled and the rest still runs."""
    t = os.environ.get("HA_TOKEN")
    if t:
        return t.strip()
    ef = HA_CFG.get("token_env_file")
    if ef:
        ef = os.path.expanduser(ef)
        if not os.path.isabs(ef):
            ef = os.path.join(HERE, ef)
        try:
            with open(ef) as f:
                for line in f:
                    if line.startswith("HA_TOKEN="):
                        return line.split("=", 1)[1].strip().strip('"').strip("'")
        except OSError:
            pass
    return None

HA_ENABLED = bool(HA_CFG.get("enabled", True))
TOKEN = load_token()
if HA_ENABLED and not TOKEN:
    HA_ENABLED = False
    print("[config] Home Assistant token not set -- HA controls disabled (demo mode).", flush=True)

# ---- what the UI may DISPLAY (read-only states) ----
_ENT = HA_CFG.get("entities") or {}
DISPLAY = {
    "lamp": _ENT.get("lamp", ""),
    "appletv": _ENT.get("apple_tv", ""),
    "tv": _ENT.get("tv", ""),
}

# ---- what the UI may DO. Client sends an action id, never a raw entity/service. ----
APPLE_MP = _ENT.get("apple_tv", "")
APPLE_RMT = _ENT.get("apple_tv_remote", "")
LAMP = _ENT.get("lamp", "")
_SCRIPTS = HA_CFG.get("scripts") or {}
# apps the UI offers -> the "source" string your open_app script selects on the TV
APPS = HA_CFG.get("apps") or {}
DPAD = {"up", "down", "left", "right", "select", "menu", "home", "play_pause"}

def ha(method, path, data=None, timeout=10):
    req = urllib.request.Request(HA + path, method=method)
    req.add_header("Authorization", "Bearer " + TOKEN)
    body = None
    if data is not None:
        body = json.dumps(data).encode()
        req.add_header("Content-Type", "application/json")
    with urllib.request.urlopen(req, data=body, timeout=timeout) as r:
        return r.status, r.read()

def call(domain, service, data):
    return ha("POST", f"/api/services/{domain}/{service}", data)

def _run_script(key, data):
    name = _SCRIPTS.get(key, "")
    if not name:
        return 501, b'{"error":"script not configured"}'
    svc = name.split(".", 1)[1] if name.startswith("script.") else name
    return call("script", svc, data)

def do_action(body):
    if not HA_ENABLED:
        return 503, b'{"error":"home assistant not configured"}'
    act = body.get("do")
    if act == "lamp_on" and LAMP:     return call("switch", "turn_on",  {"entity_id": LAMP})
    if act == "lamp_off" and LAMP:    return call("switch", "turn_off", {"entity_id": LAMP})
    if act == "lamp_toggle" and LAMP: return call("switch", "toggle",   {"entity_id": LAMP})
    if act == "appletv_on" and APPLE_MP:  return call("media_player", "turn_on",  {"entity_id": APPLE_MP})
    if act == "appletv_off" and APPLE_MP: return call("media_player", "turn_off", {"entity_id": APPLE_MP})
    if act == "play_pause" and APPLE_MP:  return call("media_player", "media_play_pause", {"entity_id": APPLE_MP})
    if act == "movie_time":  return _run_script("movie_time", {})
    if act == "all_off":     return _run_script("all_off", {})
    if act == "open_app":
        src = APPS.get(body.get("app"))
        if not src: return 400, b'{"error":"app not allowed"}'
        return _run_script("open_app", {"app": src})
    if act == "dpad":
        cmd = body.get("command")
        if cmd not in DPAD: return 400, b'{"error":"command not allowed"}'
        if not APPLE_RMT: return 501, b'{"error":"remote not configured"}'
        return call("remote", "send_command", {"entity_id": APPLE_RMT, "command": cmd})
    return 400, b'{"error":"unknown action"}'

def _finish_run():
    """Finalize the current run: snapshot the summary, reset accumulators, park in
    'finished' so the dashboard shows the summary card, and reset the board to idle."""
    el = TREAD["run_elapsed"]; dist = TREAD["dist_mi"]
    avg = (dist / (el / 3600.0)) if el > 0 else 0.0   # avg speed = distance / time (mph)
    # finalize the delta telemetry: make sure the last checkpoint marks the true run end
    cps = [list(c) for c in TREAD["cps"]]
    end_ms, end_m = int(el * 1000), round(dist * 1609.344, 2)
    if not cps or cps[-1][0] < end_ms - 500:
        cps.append([end_ms, end_m, round((cps[-1][2] if cps else avg * 0.44704), 3), round(TREAD["max_incline"], 1)])
    TREAD["last_summary"] = {
        "distance": round(dist, 2),
        "elapsed_s": el,
        "time": f"{el // 60}:{el % 60:02d}",
        "avg_speed": round(avg, 1),
        "max_incline": round(TREAD["max_incline"], 1),
        "ended_ts": time.time(),
        "checkpoints": cps,
    }
    TREAD["state"] = "finished"
    TREAD["pause_until"] = 0.0
    TREAD["dist_mi"] = 0.0; TREAD["run_elapsed"] = 0; TREAD["start_ts"] = 0.0; TREAD["max_incline"] = 0.0
    TREAD["cps"] = []; TREAD["cp_sp"] = None; TREAD["cp_inc"] = None; TREAD["cp_ms"] = -100000
    _clear_active()                                     # run is done; drop the crash-safe snapshot


ACTIVE_RUN = os.path.join(HERE, "active_run.json")   # crash-safe snapshot of the in-progress run

def _persist_active():
    """Snapshot the live run to disk so a server crash/restart mid-run can resume it."""
    try:
        snap = {k: TREAD[k] for k in ("state","start_ts","dist_mi","run_elapsed",
                                      "max_incline","pause_until","cps","cp_sp","cp_inc","cp_ms")}
        snap["saved_at"] = time.time()
        tmp = ACTIVE_RUN + ".tmp"
        with open(tmp, "w") as fh:
            json.dump(snap, fh)
        os.replace(tmp, ACTIVE_RUN)
    except Exception:
        pass

def _clear_active():
    try:
        os.remove(ACTIVE_RUN)
    except OSError:
        pass

def _restore_active():
    """On startup, resume an interrupted run if its snapshot is recent (< 15 min)."""
    try:
        if not os.path.exists(ACTIVE_RUN):
            return
        with open(ACTIVE_RUN) as fh:
            s = json.load(fh)
        if time.time() - s.get("saved_at", 0) > 900 or s.get("state") not in ("running", "paused"):
            _clear_active(); return
        for k in ("state","dist_mi","run_elapsed","max_incline","cps","cp_sp","cp_inc","cp_ms"):
            if k in s:
                TREAD[k] = s[k]
        TREAD["start_ts"] = time.time() - TREAD["run_elapsed"]      # continue elapsed, don't count downtime
        TREAD["last_ts"] = 0.0
        TREAD["active"] = (TREAD["state"] == "running")
        TREAD["pause_until"] = (time.time() + PAUSE_SECONDS) if TREAD["state"] == "paused" else 0.0
        print(f"restored run: {TREAD['dist_mi']:.2f} mi, {TREAD['run_elapsed']}s, "
              f"{len(TREAD['cps'])} checkpoints", flush=True)
    except Exception:
        pass

def _record_checkpoint(mph, incline):
    """Append a delta-compressed checkpoint if the run changed meaningfully."""
    if not TREAD["start_ts"]:
        return
    mps = mph * 0.44704
    cum_m = TREAD["dist_mi"] * 1609.344
    ms = int((time.time() - TREAD["start_ts"]) * 1000)
    sp, inc = TREAD["cp_sp"], TREAD["cp_inc"]
    changed = (sp is None or abs(mps - sp) >= 0.0447          # >= 0.1 mph
               or inc is None or abs(incline - inc) >= 0.5    # >= 0.5 % grade
               or (ms - TREAD["cp_ms"]) >= 15000)             # 15 s heartbeat
    if changed and len(TREAD["cps"]) < 6000:
        TREAD["cps"].append([ms, round(cum_m, 2), round(mps, 3), round(incline, 1)])
        TREAD["cp_sp"], TREAD["cp_inc"], TREAD["cp_ms"] = mps, incline, ms


def treadmill_ingest(body):
    """Accept one raw reading from the telemetry reader, drive the workout state machine
    (idle/running/paused/finished), and write metrics.json for the dashboard."""
    now = time.time()
    try:
        kph = float(body.get("kph", 0) or 0)
        incline = float(body.get("incline", 0) or 0)
        mode = int(body.get("mode", 0) or 0)
    except Exception:
        kph, incline, mode = 0.0, 0.0, 0
    mph = kph * 0.621371
    moving = kph > 0.1
    gap = now - TREAD["last_ts"] if TREAD["last_ts"] else 999
    st = TREAD["state"]
    if moving:
        if st in ("idle", "finished"):
            # fresh run: reset distance/time/elevation + telemetry recorder
            TREAD["start_ts"] = now; TREAD["dist_mi"] = 0.0; TREAD["run_elapsed"] = 0; TREAD["max_incline"] = 0.0
            TREAD["cps"] = []; TREAD["cp_sp"] = None; TREAD["cp_inc"] = None; TREAD["cp_ms"] = -100000
        elif st == "paused":
            # resume: continue from the frozen elapsed so time/distance carry over
            TREAD["start_ts"] = now - TREAD["run_elapsed"]
        TREAD["state"] = "running"
        TREAD["active"] = True
        if 0 < gap < 3:
            TREAD["dist_mi"] += mph * (gap / 3600.0)
        TREAD["run_elapsed"] = int(now - TREAD["start_ts"]) if TREAD["start_ts"] else 0
        if incline > TREAD["max_incline"]:
            TREAD["max_incline"] = incline
        _record_checkpoint(mph, incline)
    else:
        TREAD["active"] = False
        if st == "running":
            TREAD["state"] = "paused"; TREAD["pause_until"] = now + PAUSE_SECONDS   # belt stopped -> pause w/ countdown
        elif st == "paused" and now >= TREAD["pause_until"]:
            _finish_run()                                                            # countdown expired -> auto-finish
    TREAD["last_ts"] = now
    elapsed = TREAD["run_elapsed"]
    pause_remaining = max(0, int(TREAD["pause_until"] - now)) if TREAD["state"] == "paused" else 0
    data = {
        "active": bool(moving),
        "connected": True,
        "speed": round(mph, 2),
        "incline": round(incline, 1),
        "distance": round(TREAD["dist_mi"], 3),
        "elapsed_s": elapsed,
        "time": f"{elapsed // 60}:{elapsed % 60:02d}",
        "mode": mode,
        "wk_state": TREAD["state"],
        "pause_remaining": pause_remaining,
        "max_incline": round(TREAD["max_incline"], 1),
        "summary": TREAD["last_summary"],
    }
    tmp = os.path.join(HERE, "metrics.json.tmp")
    with open(tmp, "w") as fh:
        json.dump(data, fh)
    os.replace(tmp, os.path.join(HERE, "metrics.json"))
    if TREAD["state"] in ("running", "paused"):
        _persist_active()      # crash-safe: survives a server restart mid-run
    return data




def session_set(body):
    """The only non-belt session transitions the dashboard can trigger:
      - finish:  finalize the current run now  -> summary card
      - dismiss: clear the summary card        -> idle
    Neither moves the belt (there is no belt actuation in this project)."""
    action = str(body.get("action", "")).lower()
    if action == "finish":
        if TREAD["state"] in ("running", "paused"):
            _finish_run()
    elif action == "dismiss":
        TREAD["state"] = "idle"
    return {"wk_state": TREAD["state"]}


def get_state():
    out = {}
    if not HA_ENABLED:
        return out
    for key, ent in DISPLAY.items():
        if not ent:
            continue
        try:
            _, raw = ha("GET", "/api/states/" + ent, timeout=6)
            d = json.loads(raw)
            st = d.get("state")
            if key == "lamp":
                out["lamp"] = (st == "on")
            elif key == "tv":
                out["tv_on"] = st in ("on", "playing", "idle", "paused")
            elif key == "appletv":
                a = d.get("attributes", {})
                out["appletv"] = {
                    "state": st,
                    "app": a.get("app_name"),
                    "title": a.get("media_title"),
                }
        except Exception:
            out[key] = None
    return out

class H(BaseHTTPRequestHandler):
    def log_message(self, *a):  # quiet; never log tokens/paths verbosely
        pass

    def _send(self, code, body, ctype="application/json"):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path in ("/", "/index.html"):
            try:
                with open(os.path.join(HERE, "index.html"), "rb") as f:
                    return self._send(200, f.read(), "text/html; charset=utf-8")
            except FileNotFoundError:
                return self._send(404, b"no index")
        if self.path == "/logo.svg":
            try:
                with open(os.path.join(HERE, "logo.svg"), "rb") as f:
                    return self._send(200, f.read(), "image/svg+xml")
            except FileNotFoundError:
                return self._send(404, b"no logo")
        if self.path.startswith("/icons/") and self.path.endswith(".svg"):
            name = os.path.basename(self.path)   # basename neutralizes any ../ traversal
            p = os.path.join(HERE, "icons", name)
            if os.path.isfile(p):
                try:
                    with open(p, "rb") as f:
                        return self._send(200, f.read(), "image/svg+xml")
                except Exception:
                    pass
            return self._send(404, b"no icon")
        if self.path == "/api/treadmill":
            # Served from metrics.json if a live reader is writing it (fresh < 10s),
            # otherwise idle. Lets us wire the data feed later with no UI change.
            try:
                f = os.path.join(HERE, "metrics.json")
                if os.path.exists(f) and (time.time() - os.path.getmtime(f)) < 10:
                    with open(f, "rb") as fh:
                        return self._send(200, fh.read())
            except Exception:
                pass
            return self._send(200, b'{"active": false, "connected": false}')
        if self.path == "/api/state":
            try:
                return self._send(200, json.dumps(get_state()).encode())
            except Exception as e:
                return self._send(502, json.dumps({"error": "ha unreachable"}).encode())
        if self.path == "/api/users":
            try:
                return self._send(200, json.dumps(users_list()).encode())
            except Exception:
                return self._send(500, b'{"error":"users failed"}')
        if self.path == "/api/pacers":
            try:
                return self._send(200, json.dumps(pacers_list()).encode())
            except Exception:
                return self._send(500, b'{"error":"pacers failed"}')
        if self.path.startswith("/assets/avatars/") and (self.path.endswith(".svg") or self.path.endswith(".png")):
            name = os.path.basename(self.path)
            p = os.path.join(HERE, "assets", "avatars", name)
            if os.path.isfile(p):
                ctype = "image/png" if name.endswith(".png") else "image/svg+xml"
                with open(p, "rb") as f:
                    return self._send(200, f.read(), ctype)
            return self._send(404, b"no avatar")
        if self.path.startswith("/api/workouts"):
            u = urlparse(self.path)
            parts = [p for p in u.path.split("/") if p]   # api / workouts / [id] / [telemetry]
            if len(parts) == 2:
                try:
                    return self._send(200, json.dumps(workouts_list(parse_qs(u.query))).encode())
                except Exception:
                    return self._send(500, b'{"error":"query failed"}')
            if len(parts) == 4 and parts[3] == "telemetry":
                tel = workout_telemetry(parts[2])
                if tel is None:
                    return self._send(404, b'{"error":"not found"}')
                return self._send(200, json.dumps(tel).encode())
            return self._send(404, b'{"error":"not found"}')
        return self._send(404, b'{"error":"not found"}')

    def do_POST(self):
        if self.path == "/api/screen":
            # Screen brightness was a kiosk-tablet nicety (adb); omitted from the
            # public build. Accept + ignore so the dashboard's optional ping no-ops.
            try:
                n = int(self.headers.get("Content-Length", 0))
                if n:
                    self.rfile.read(n)
            except Exception:
                pass
            return self._send(200, b'{"ok":true}')
        if self.path == "/api/workouts":
            try:
                n = int(self.headers.get("Content-Length", 0))
                body = json.loads(self.rfile.read(n) or b"{}")
            except Exception:
                return self._send(400, b'{"error":"bad json"}')
            wid, res = workout_save(body)
            if wid is None:
                return self._send(400, json.dumps({"ok": False, "error": res}).encode())
            return self._send(201, json.dumps({"ok": True, "workout_id": wid, **res}).encode())
        if self.path == "/api/screen/awake":
            # dashboard heartbeat: it's awake/active (touched recently)
            try:
                n = int(self.headers.get("Content-Length", 0))
                if n:
                    self.rfile.read(n)
            except Exception:
                pass
            SCREEN["awake_ts"] = time.time()
            return self._send(200, b'{"ok":true}')
        if self.path == "/api/users":
            try:
                n = int(self.headers.get("Content-Length", 0))
                body = json.loads(self.rfile.read(n) or b"{}")
            except Exception:
                return self._send(400, b'{"error":"bad json"}')
            uid, res = users_add(body)
            if uid is None:
                return self._send(400, json.dumps({"ok": False, "error": res}).encode())
            return self._send(201, json.dumps({"ok": True, **res}).encode())
        if self.path == "/api/pacers":
            try:
                n = int(self.headers.get("Content-Length", 0))
                body = json.loads(self.rfile.read(n) or b"{}")
            except Exception:
                return self._send(400, b'{"error":"bad json"}')
            pid, res = pacers_add(body)
            if pid is None:
                return self._send(400, json.dumps({"ok": False, "error": res}).encode())
            return self._send(201, json.dumps({"ok": True, **res}).encode())
        if self.path == "/api/treadmill/ingest":
            try:
                n = int(self.headers.get("Content-Length", 0))
                body = json.loads(self.rfile.read(n) or b"{}")
            except Exception:
                return self._send(400, b'{"error":"bad json"}')
            try:
                return self._send(200, json.dumps(treadmill_ingest(body)).encode())
            except Exception as e:
                return self._send(500, json.dumps({"error": str(e)}).encode())
        if self.path == "/api/treadmill/session":
            try:
                n = int(self.headers.get("Content-Length", 0))
                body = json.loads(self.rfile.read(n) or b"{}")
            except Exception:
                return self._send(400, b'{"error":"bad json"}')
            try:
                return self._send(200, json.dumps(session_set(body)).encode())
            except Exception as e:
                return self._send(500, json.dumps({"error": str(e)}).encode())
        if self.path != "/api/action":
            return self._send(404, b'{"error":"not found"}')
        try:
            n = int(self.headers.get("Content-Length", 0))
            body = json.loads(self.rfile.read(n) or b"{}")
        except Exception:
            return self._send(400, b'{"error":"bad json"}')
        try:
            code, resp = do_action(body)
            ok = 200 <= code < 300
            return self._send(200 if ok else code,
                              json.dumps({"ok": ok}).encode())
        except urllib.error.URLError:
            return self._send(502, b'{"ok":false,"error":"ha unreachable"}')
        except Exception:
            return self._send(500, b'{"ok":false}')

    def do_PATCH(self):
        m = re.match(r"^/api/users/([^/]+)/preferences$", self.path)
        if not m:
            return self._send(404, b'{"error":"not found"}')
        try:
            n = int(self.headers.get("Content-Length", 0))
            body = json.loads(self.rfile.read(n) or b"{}")
        except Exception:
            return self._send(400, b'{"error":"bad json"}')
        ok = user_update_prefs(m.group(1), body)
        return self._send(200 if ok else 400, json.dumps({"ok": ok}).encode())

    def do_DELETE(self):
        parts = [p for p in urlparse(self.path).path.split("/") if p]   # api / workouts / <id>
        if len(parts) == 3 and parts[0] == "api" and parts[1] == "workouts":
            try:
                ok = workout_delete(parts[2])
            except Exception:
                return self._send(500, b'{"error":"delete failed"}')
            return self._send(200 if ok else 404, json.dumps({"ok": ok}).encode())
        return self._send(404, b'{"error":"not found"}')

# ===================== Workout store (local SQLite) =====================
# 100% local, single server process, stdlib sqlite3, WAL. Canonical SI units; the
# UI converts to mi/mph. Multi-user. Telemetry is DELTA-compressed by the recorder
# (a checkpoint only on speed change >= 0.0447 m/s, incline >= 0.5%, or a 15 s
# heartbeat) -> variable interval, which the time-weighted sparkline and the race
# interpolation both handle.
WORKOUTS_DB = os.path.join(HERE, "treadmill_runs.db")
# Optional: readable per-run JSON logs exported to a directory (the live DB stays
# local either way). Empty string = disabled. Set via config.json "logs_dir".
LOGS_DIR = os.path.expanduser(os.environ.get("TREADMILL_LOGS_DIR", CFG.get("logs_dir", "") or ""))
_db_lock = threading.Lock()

def export_workout_log(rec, display_name=None):
    """Write one human-readable JSON log file per saved workout to the share.
    Best-effort: never let a share hiccup break the save."""
    try:
        if not os.path.isdir(LOGS_DIR):
            return
        MI = 1609.344
        ts = int(rec.get("started_at") or time.time())
        lt = time.localtime(ts)
        dm = float(rec.get("distance_m") or 0)
        du = int(rec.get("duration_sec") or 0)
        ms = float(rec.get("avg_speed_mps") or 0)
        xs = float(rec.get("max_speed_mps") or 0)
        out = {
            "title": rec.get("title") or "Untitled run",
            "runner": display_name or rec.get("user_id"),
            "date": time.strftime("%Y-%m-%d", lt),
            "time": time.strftime("%H:%M:%S", lt),
            "distance_mi": round(dm / MI, 3),
            "duration": f"{du // 60}:{du % 60:02d}",
            "avg_speed_mph": round(ms * 2.236936, 2),
            "max_speed_mph": round(xs * 2.236936, 2),
            "avg_incline_pct": round(float(rec.get("avg_incline_pct") or 0.0), 1),
            "elevation_gain_m": round(float(rec.get("elevation_gain_m") or 0.0), 1),
            "workout_type": rec.get("workout_type"),
            "split_strategy": rec.get("split_strategy"),
            "is_pr": bool(rec.get("is_pr")),
            "pr_bucket": rec.get("pr_bucket"),
            "distance_m": round(dm, 1),
            "duration_sec": du,
            "avg_speed_mps": round(ms, 3),
            "workout_id": rec.get("workout_id"),
        }
        safe_title = re.sub(r"[^A-Za-z0-9._-]+", "-", (out["title"] or "run")).strip("-")[:40] or "run"
        safe_user = re.sub(r"[^A-Za-z0-9._-]+", "-", str(rec.get("user_id") or "user"))
        fn = f"{out['date']}_{time.strftime('%H%M%S', lt)}_{safe_user}_{safe_title}.json"
        path = os.path.join(LOGS_DIR, fn)
        tmp = path + ".tmp"
        with open(tmp, "w") as f:
            json.dump(out, f, indent=2)
            f.write("\n")
        os.replace(tmp, path)
    except Exception as e:
        print(f"[log-export] skipped: {e}", flush=True)
PR_BUCKETS = [(1000.0, "1K"), (1609.34, "1MI"), (5000.0, "5K"), (8000.0, "8K"), (10000.0, "10K")]
VALID_TYPES = {"STEADY", "INTERVALS", "TEMPO", "INCLINE_WALK", "RACE_SIM"}
VALID_SPLITS = {"EVEN", "NEGATIVE", "POSITIVE", "VARIABLE"}

SCHEMA = """
PRAGMA journal_mode=WAL;
PRAGMA synchronous=NORMAL;
CREATE TABLE IF NOT EXISTS users (
  user_id           TEXT PRIMARY KEY,
  display_name      TEXT NOT NULL,
  default_avatar_id TEXT NOT NULL,
  preferred_theme   TEXT NOT NULL DEFAULT 'DARK' CHECK (preferred_theme IN ('DARK','LIGHT'))
);
INSERT OR IGNORE INTO users (user_id, display_name, default_avatar_id, preferred_theme) VALUES
  ('runner_one','Runner One','running_man','DARK'),
  ('runner_two','Runner Two','fit_woman','LIGHT'),
  ('guest','Guest','guest','DARK');
CREATE TABLE IF NOT EXISTS workouts (
  workout_id       TEXT PRIMARY KEY,
  title            TEXT,
  user_id          TEXT NOT NULL DEFAULT 'runner_one' REFERENCES users(user_id),
  started_at       INTEGER NOT NULL,
  duration_sec     INTEGER NOT NULL,
  distance_m       REAL NOT NULL,
  avg_speed_mps    REAL NOT NULL,
  max_speed_mps    REAL NOT NULL,
  avg_incline_pct  REAL NOT NULL DEFAULT 0.0,
  elevation_gain_m REAL NOT NULL DEFAULT 0.0,
  workout_type     TEXT NOT NULL DEFAULT 'STEADY' CHECK (workout_type IN ('STEADY','INTERVALS','TEMPO','INCLINE_WALK','RACE_SIM')),
  split_strategy   TEXT NOT NULL DEFAULT 'EVEN' CHECK (split_strategy IN ('EVEN','NEGATIVE','POSITIVE','VARIABLE')),
  avg_hr_bpm       INTEGER,
  hr_zone_primary  INTEGER CHECK (hr_zone_primary BETWEEN 1 AND 5),
  sparkline_bins   TEXT NOT NULL,
  is_pinned        INTEGER NOT NULL DEFAULT 0,
  is_pr            INTEGER NOT NULL DEFAULT 0,
  pr_bucket        TEXT,
  checkpoints_json TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_workouts_search ON workouts (started_at DESC, distance_m, avg_speed_mps);
CREATE INDEX IF NOT EXISTS idx_workouts_user_search ON workouts (user_id, started_at DESC, distance_m, avg_speed_mps);
"""

def db_init():
    with closing(sqlite3.connect(WORKOUTS_DB)) as c:
        c.executescript(SCHEMA); c.commit()
        # migration: add title to pre-existing workouts tables (no-op if already there)
        try:
            c.execute("ALTER TABLE workouts ADD COLUMN title TEXT"); c.commit()
        except Exception:
            pass

def _db():
    c = sqlite3.connect(WORKOUTS_DB, timeout=5)
    c.row_factory = sqlite3.Row
    return c

def sparkline_from_checkpoints(cps, bins=20):
    """Time-weighted: sample speed at `bins` even TIME points across the run, so
    delta-compressed (non-uniform) checkpoints don't skew the curve. Normalised 0..1."""
    pts = [(row[0], row[2]) for row in cps if len(row) >= 3]
    if not pts:
        return [0.0] * bins
    t_end = pts[-1][0] or 1
    mx = max(s for _, s in pts) or 1.0
    out, j = [], 0
    for i in range(bins):
        tt = t_end * i / (bins - 1) if bins > 1 else 0
        while j + 1 < len(pts) and pts[j + 1][0] <= tt:
            j += 1
        out.append(round(pts[j][1] / mx, 3))
    return out

def time_to_distance_ms(cps, metres):
    for row in cps:
        if len(row) >= 2 and row[1] >= metres:
            return row[0]
    return None

def classify_split(cps, distance_m):
    """Rough split strategy from the speed trace: first half vs second half, plus
    overall variability. Used when the client doesn't supply split_strategy."""
    import statistics
    half = distance_m / 2.0
    first, second, alls = [], [], []
    for row in cps:
        if len(row) < 3:
            continue
        alls.append(row[2])
        (first if row[1] <= half else second).append(row[2])
    if not first or not second:
        return "EVEN"
    cv = (statistics.pstdev(alls) / (statistics.mean(alls) or 1)) if alls else 0
    if cv > 0.18:
        return "VARIABLE"
    a, b = statistics.mean(first), statistics.mean(second)
    if b > a * 1.06:
        return "NEGATIVE"
    if b < a * 0.94:
        return "POSITIVE"
    return "EVEN"

def compute_pr(cps, distance_m, user_id):
    """PR vs the SAME user's prior runs. Returns (is_pr, pr_bucket) for the largest
    standard bucket this run's time beats. O(n) scan of that user's checkpoints."""
    reached = [(m, l) for (m, l) in PR_BUCKETS if distance_m >= m]
    if not reached:
        return 0, None
    with closing(_db()) as c:
        prior = [r[0] for r in c.execute(
            "SELECT checkpoints_json FROM workouts WHERE user_id=?", (user_id,)).fetchall()]
    prior_cps = []
    for pj in prior:
        try:
            prior_cps.append(json.loads(pj))
        except Exception:
            pass
    best = None
    for m, label in reached:   # ascending -> keep the largest bucket beaten
        mine = time_to_distance_ms(cps, m)
        if mine is None:
            continue
        prior_best = None
        for pc in prior_cps:
            t = time_to_distance_ms(pc, m)
            if t is not None and (prior_best is None or t < prior_best):
                prior_best = t
        if prior_best is None or mine < prior_best:
            best = label
    return (1, best) if best else (0, None)

def users_list():
    with closing(_db()) as c:
        return [dict(r) for r in c.execute(
            "SELECT user_id, display_name, default_avatar_id, preferred_theme FROM users").fetchall()]

def user_update_prefs(user_id, body):
    sets, args = [], []
    if "default_avatar_id" in body:
        sets.append("default_avatar_id=?"); args.append(str(body["default_avatar_id"]))
    if body.get("preferred_theme") in ("DARK", "LIGHT"):
        sets.append("preferred_theme=?"); args.append(body["preferred_theme"])
    if not sets:
        return False
    args.append(user_id)
    with _db_lock, closing(_db()) as c:
        cur = c.execute("UPDATE users SET " + ", ".join(sets) + " WHERE user_id=?", args)
        c.commit()
        return cur.rowcount > 0

def users_add(body):
    """Add a user from the on-screen 'add user' flow. Slugs the name to an id."""
    name = str(body.get("name", "")).strip()
    if not name:
        return None, "name required"
    base = re.sub(r'[^a-z0-9]+', '_', name.lower()).strip('_') or "user"
    avatar = str(body.get("default_avatar_id") or "guest")
    theme = body.get("preferred_theme") if body.get("preferred_theme") in ("DARK", "LIGHT") else "DARK"
    with _db_lock, closing(_db()) as c:
        uid, n = base, 2
        while c.execute("SELECT 1 FROM users WHERE user_id=?", (uid,)).fetchone():
            uid = f"{base}_{n}"; n += 1
        c.execute("INSERT INTO users (user_id, display_name, default_avatar_id, preferred_theme) VALUES (?,?,?,?)",
                  (uid, name, avatar, theme))
        c.commit()
    return uid, {"user_id": uid, "display_name": name, "default_avatar_id": avatar, "preferred_theme": theme}

# ---- pacing presets: virtual runners to CHASE, stored as JSON in data/ ----
DATA_DIR = os.path.join(HERE, "data")
PACERS_FILE = os.path.join(DATA_DIR, "pacers.json")
DEFAULT_PACERS = [
    {"id": "walk",  "label": "Walk",       "mph": 3.0},
    {"id": "brisk", "label": "Brisk Walk", "mph": 4.0},
    {"id": "jog",   "label": "Easy Jog",   "mph": 5.0},
    {"id": "run",   "label": "Run",        "mph": 6.0},
    {"id": "tempo", "label": "Tempo",      "mph": 7.0},
    {"id": "fast",  "label": "Fast",       "mph": 8.0},
]
def _ensure_data():
    os.makedirs(DATA_DIR, exist_ok=True)
    if not os.path.isfile(PACERS_FILE):
        with open(PACERS_FILE, "w") as f:
            json.dump(DEFAULT_PACERS, f, indent=2)
def pacers_list():
    _ensure_data()
    try:
        with open(PACERS_FILE) as f:
            return json.load(f)
    except Exception:
        return list(DEFAULT_PACERS)
def pacers_add(body):
    label = str(body.get("label", "")).strip()
    try:
        mph = float(body.get("mph"))
    except Exception:
        return None, "mph required"
    if not label or mph <= 0 or mph > 12:
        return None, "label + mph (0-12) required"
    cur = pacers_list()
    base = re.sub(r'[^a-z0-9]+', '_', label.lower()).strip('_') or f"pacer{len(cur)+1}"
    pid, n, ids = base, 2, {p.get("id") for p in cur}
    while pid in ids:
        pid = f"{base}_{n}"; n += 1
    item = {"id": pid, "label": label, "mph": round(mph, 2)}
    cur.append(item)
    with _db_lock:
        with open(PACERS_FILE, "w") as f:
            json.dump(cur, f, indent=2)
    return pid, item

# every column EXCEPT checkpoints_json, so the list payload stays small
LIST_COLS = ("workout_id,title,user_id,started_at,duration_sec,distance_m,avg_speed_mps,max_speed_mps,"
             "avg_incline_pct,elevation_gain_m,workout_type,split_strategy,avg_hr_bpm,"
             "hr_zone_primary,sparkline_bins,is_pinned,is_pr,pr_bucket")

def workouts_list(q):
    def num(k):
        v = q.get(k, [None])[0]
        try:
            return float(v) if v is not None else None
        except Exception:
            return None
    where, args = [], []
    uid = (q.get("user_id", [None])[0] or "").strip()
    if uid:
        where.append("user_id=?"); args.append(uid)
    for key, col, op in (("min_dist_m", "distance_m", ">="), ("max_dist_m", "distance_m", "<="),
                         ("min_speed_mps", "avg_speed_mps", ">="), ("max_speed_mps", "avg_speed_mps", "<=")):
        v = num(key)
        if v is not None:
            where.append(f"{col} {op} ?"); args.append(v)
    days = num("days")
    if days is not None:
        where.append("started_at >= ?"); args.append(int(time.time() - days * 86400))
    df, dt = num("date_from"), num("date_to")
    if df is not None:
        where.append("started_at >= ?"); args.append(int(df))
    if dt is not None:
        where.append("started_at <= ?"); args.append(int(dt))
    wtype = (q.get("workout_type", [None])[0] or "").strip()
    if wtype:
        where.append("workout_type=?"); args.append(wtype)
    if (q.get("pinned_or_pr", [None])[0] or "").lower() in ("1", "true", "yes"):
        where.append("(is_pinned=1 OR is_pr=1)")
    qtext = (q.get("q", [None])[0] or "").strip()
    if qtext:
        like = "%" + qtext.upper() + "%"
        where.append("(UPPER(workout_type) LIKE ? OR UPPER(IFNULL(pr_bucket,'')) LIKE ?)")
        args += [like, like]
    lim = int(num("limit") or 50)
    lim = max(1, min(lim, 500))
    sql = "SELECT " + LIST_COLS + " FROM workouts"
    if where:
        sql += " WHERE " + " AND ".join(where)
    sql += " ORDER BY started_at DESC LIMIT ?"
    args.append(lim)
    with closing(_db()) as c:
        rows = c.execute(sql, args).fetchall()
    out = []
    for r in rows:
        d = dict(r)
        try:
            d["sparkline_bins"] = json.loads(d["sparkline_bins"])
        except Exception:
            d["sparkline_bins"] = []
        d["is_pr"] = bool(d["is_pr"]); d["is_pinned"] = bool(d["is_pinned"])
        out.append(d)
    return out

def workout_telemetry(wid):
    with closing(_db()) as c:
        r = c.execute("""SELECT w.workout_id, w.user_id, u.display_name, w.distance_m,
                                w.duration_sec, w.checkpoints_json
                         FROM workouts w LEFT JOIN users u ON u.user_id = w.user_id
                         WHERE w.workout_id = ?""", (wid,)).fetchone()
    if not r:
        return None
    d = dict(r)
    try:
        d["checkpoints"] = json.loads(d.pop("checkpoints_json"))
    except Exception:
        d["checkpoints"] = []
    return d


def workout_delete(wid):
    """Delete one saved workout. Checkpoints live inline in the row, so no join cleanup."""
    with closing(_db()) as c:
        cur = c.execute("DELETE FROM workouts WHERE workout_id = ?", (wid,))
        c.commit()
        return cur.rowcount > 0

def workout_save(body):
    cps = body.get("checkpoints_json") or body.get("checkpoints") or []
    if not cps:
        # summary-only save (Finish card): synthesize a minimal 2-point track from the totals
        dm = float(body.get("distance_m") or 0)
        du = int(body.get("duration_sec") or 0)
        sp = float(body.get("avg_speed_mps") or (dm / du if du else 0))
        cps = [[0, 0.0, sp], [du * 1000, dm, sp]]
    if not isinstance(cps, list) or not cps:
        return None, "checkpoints required"
    last = cps[-1]
    title = (str(body.get("title") or "").strip() or None)
    uid = body.get("user_id") or "runner_one"
    wid = body.get("workout_id") or str(uuid.uuid4())
    distance_m = float(body.get("distance_m") or (last[1] if len(last) >= 2 else 0))
    dur = int(body.get("duration_sec") or (last[0] / 1000 if last else 0))
    speeds = [row[2] for row in cps if len(row) >= 3]
    wtype = body.get("workout_type")
    if wtype not in VALID_TYPES:
        wtype = "STEADY"
    split = body.get("split_strategy")
    if split not in VALID_SPLITS:
        split = classify_split(cps, distance_m)
    rec = {
        "workout_id": wid, "title": title, "user_id": uid,
        "started_at": int(body.get("started_at") or time.time()),
        "duration_sec": dur, "distance_m": distance_m,
        "avg_speed_mps": float(body.get("avg_speed_mps") or (distance_m / dur if dur else 0)),
        "max_speed_mps": float(body.get("max_speed_mps") or (max(speeds) if speeds else 0)),
        "avg_incline_pct": float(body.get("avg_incline_pct") or 0.0),
        "elevation_gain_m": float(body.get("elevation_gain_m") or 0.0),
        "workout_type": wtype, "split_strategy": split,
        "avg_hr_bpm": body.get("avg_hr_bpm"), "hr_zone_primary": body.get("hr_zone_primary"),
        "sparkline_bins": json.dumps(body.get("sparkline_bins") or sparkline_from_checkpoints(cps)),
        "is_pinned": 1 if body.get("is_pinned") else 0,
        "checkpoints_json": json.dumps(cps),
    }
    with _db_lock:
        pr, bucket = compute_pr(cps, distance_m, uid)
        rec["is_pr"], rec["pr_bucket"] = pr, bucket
        dname = None
        with closing(_db()) as c:
            c.execute("""INSERT OR REPLACE INTO workouts
              (workout_id,title,user_id,started_at,duration_sec,distance_m,avg_speed_mps,max_speed_mps,
               avg_incline_pct,elevation_gain_m,workout_type,split_strategy,avg_hr_bpm,hr_zone_primary,
               sparkline_bins,is_pinned,is_pr,pr_bucket,checkpoints_json)
              VALUES (:workout_id,:title,:user_id,:started_at,:duration_sec,:distance_m,:avg_speed_mps,:max_speed_mps,
               :avg_incline_pct,:elevation_gain_m,:workout_type,:split_strategy,:avg_hr_bpm,:hr_zone_primary,
               :sparkline_bins,:is_pinned,:is_pr,:pr_bucket,:checkpoints_json)""", rec)
            c.commit()
            try:
                row = c.execute("SELECT display_name FROM users WHERE user_id=?", (uid,)).fetchone()
                if row: dname = row[0]
            except Exception: pass
    export_workout_log(rec, dname)
    return wid, {"is_pr": bool(pr), "pr_bucket": bucket}
if __name__ == "__main__":
    db_init()
    _restore_active()           # resume an interrupted run if the server was restarted mid-workout
    srv = ThreadingHTTPServer(("0.0.0.0", PORT), H)
    print(f"treadmill-chaser on :{PORT}  (home assistant: {'on' if HA_ENABLED else 'off'})", flush=True)
    srv.serve_forever()
