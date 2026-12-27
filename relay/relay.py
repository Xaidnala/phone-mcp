"""
Phone MCP relay — multi-user.

Each user has a permanent key (created on the admin page; keys can be deleted
but never edited). A user's phone keeps a WebSocket open to
    wss://<host>/phone?key=USER_KEY
and that user's Claude connector talks MCP to
    https://<host>/USER_KEY/mcp
Requests are passed to that user's phone only.

RELAY_KEY (from .env) is the admin key: it opens /admin and also works as the
phone key of the built-in "admin" user.
"""
import asyncio
import hashlib
import json
import logging
import os
import re
import shutil
import secrets
import time
from pathlib import Path

from aiohttp import web, WSMsgType

ADMIN_KEY = os.environ.get("RELAY_KEY", "").strip()
PORT = int(os.environ.get("PORT", "7070"))
TIMEOUT = float(os.environ.get("REQUEST_TIMEOUT", "90"))
DATA_DIR = Path(os.environ.get("DATA_DIR", "/data"))
USERS_FILE = DATA_DIR / "users.json"

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
log = logging.getLogger("relay")

# key -> {"name": str, "created": float}
users: dict = {}
# key -> {"ws": WebSocketResponse, "since": float, "ip": str}
phones: dict = {}
# request id -> Future
pending: dict = {}


# ---------- users ----------

def load_users():
    global users
    try:
        users = json.loads(USERS_FILE.read_text())
    except FileNotFoundError:
        users = {}
    except Exception as e:
        log.error("could not read %s: %s", USERS_FILE, e)
        users = {}


def save_users():
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    tmp = USERS_FILE.with_suffix(".tmp")
    tmp.write_text(json.dumps(users, indent=1))
    tmp.replace(USERS_FILE)


DEFAULT_PASSWORD = "1234"


def hash_pw(password: str, salt: str) -> str:
    return hashlib.pbkdf2_hmac("sha256", password.encode(), bytes.fromhex(salt), 100_000).hex()


def set_password(u: dict, password: str):
    salt = secrets.token_hex(16)
    u["pw_salt"] = salt
    u["pw_hash"] = hash_pw(password, salt)
    u["pw_default"] = password == DEFAULT_PASSWORD


def check_password(u: dict, password: str) -> bool:
    if "pw_hash" not in u:  # users made before passwords existed
        return secrets.compare_digest(password, DEFAULT_PASSWORD)
    return secrets.compare_digest(hash_pw(password, u["pw_salt"]), u["pw_hash"])


def find_user(name: str):
    """Returns (key, user) for a user name (case-insensitive), or (None, None)."""
    n = name.strip().lower()
    for key, u in users.items():
        if u["name"].lower() == n:
            return key, u
    return None, None


def user_for_key(k: str):
    """Returns the user name for a phone/connector key, or None."""
    if not k:
        return None
    if ADMIN_KEY and secrets.compare_digest(k, ADMIN_KEY):
        return "admin"
    for key, u in users.items():
        if secrets.compare_digest(k, key):
            return u["name"]
    return None


def is_admin(request: web.Request) -> bool:
    k = request.headers.get("X-Admin-Key", "")
    return bool(ADMIN_KEY) and secrets.compare_digest(k, ADMIN_KEY)


# ---------- phone side ----------

async def phone_ws(request: web.Request):
    key = request.query.get("key", "")
    name = user_for_key(key)
    if name is None:
        log.info("phone connect rejected: unknown key")
        return web.Response(status=403, text="bad key")

    ws = web.WebSocketResponse(heartbeat=25, max_msg_size=32 * 1024 * 1024)
    await ws.prepare(request)

    device = request.query.get("device", "")[:60] or "phone"
    takeover = request.query.get("takeover") == "1"
    old = phones.get(key)
    if old is not None and not old["ws"].closed:
        same_device = old.get("device") == device and device != "phone"
        if takeover or same_device or not request.query.get("device"):
            # explicit take-over, the same phone reconnecting, or an old app version
            await old["ws"].close(message=("taken over by " + device).encode()[:120] if takeover else b"replaced")
        else:
            # another phone is already running this account: don't kick it off
            log.info("phone refused: %s already running on %s", name, old.get("device"))
            await ws.close(message=("in use by " + old.get("device", "another phone")).encode()[:120])
            return ws
    ip = request.headers.get("X-Forwarded-For", request.remote or "")
    phones[key] = {"ws": ws, "since": time.time(), "ip": ip, "device": device}
    log.info("phone connected: %s (%s) from %s", name, device, ip)

    try:
        async for msg in ws:
            if msg.type == WSMsgType.TEXT:
                try:
                    data = json.loads(msg.data)
                except ValueError:
                    continue
                fut = pending.pop(data.get("rid"), None)
                if fut is not None and not fut.done():
                    fut.set_result(data)
            elif msg.type == WSMsgType.ERROR:
                break
    finally:
        cur = phones.get(key)
        if cur is not None and cur["ws"] is ws:
            phones.pop(key, None)
        log.info("phone disconnected: %s", name)
    return ws


# ---------- Claude side ----------

def rpc_error(body: str, code: int, message: str, status: int):
    err = {"jsonrpc": "2.0", "id": None, "error": {"code": code, "message": message}}
    try:
        err["id"] = json.loads(body).get("id")
    except Exception:
        pass
    return web.json_response(err, status=status)


async def mcp(request: web.Request):
    key = request.match_info.get("key", "")
    name = user_for_key(key)
    if name is None:
        return web.Response(status=404, text="Not found")

    if request.method == "GET":
        return web.Response(status=405, text="SSE stream not supported")
    if request.method in ("DELETE", "OPTIONS"):
        return web.Response(status=200, text="")

    body = await request.text()
    phone = phones.get(key)
    if phone is None or phone["ws"].closed:
        return rpc_error(body, -32000, "The phone is not connected. Open Phone MCP and start the server.", 503)

    rid = secrets.token_hex(8)
    fut = asyncio.get_running_loop().create_future()
    pending[rid] = fut
    try:
        await phone["ws"].send_str(json.dumps({"rid": rid, "body": body}))
        data = await asyncio.wait_for(fut, TIMEOUT)
    except asyncio.TimeoutError:
        pending.pop(rid, None)
        return rpc_error(body, -32001, "The phone took too long to answer.", 504)
    except Exception as e:
        pending.pop(rid, None)
        return rpc_error(body, -32000, f"Phone error: {e}", 502)

    status = int(data.get("status", 200))
    out = data.get("body") or ""
    if status == 202 or not out:
        return web.Response(status=202)
    return web.Response(status=status, body=out.encode("utf-8"), content_type="application/json")



# ---------- shared activity + run logs (per account) ----------
# DATA_DIR/sync/<sha256(key)[:24]>/activity.jsonl
#                                   runs/<device>__<runId>/{meta.json,log.jsonl,img/NNNN.jpg}

KEEP_ACTIVITY = 1500
KEEP_RUNS = 80
MAX_IMG = 1_500_000
SAFE = re.compile(r"^[A-Za-z0-9._-]{1,80}$")


def account_dir(key: str) -> Path:
    return DATA_DIR / "sync" / hashlib.sha256(key.encode()).hexdigest()[:24]


def req_key(request: web.Request):
    """The account key from X-Key (or ?key=); returns (key, name) or (None, None)."""
    k = request.headers.get("X-Key", "") or request.query.get("key", "")
    name = user_for_key(k)
    return (k, name) if name else (None, None)


def safe(s: str) -> str:
    s = re.sub(r"[^A-Za-z0-9._-]", "_", str(s))[:80]
    return s or "x"


async def sync_activity_post(request: web.Request):
    key, name = req_key(request)
    if not key:
        return web.json_response({"error": "bad key"}, status=401)
    data = await request.json()
    device = str(data.get("device", "phone"))[:60]
    lines = data.get("lines") or []
    d = account_dir(key)
    d.mkdir(parents=True, exist_ok=True)
    f = d / "activity.jsonl"
    with f.open("a") as out:
        for ln in lines[-500:]:
            out.write(json.dumps({"t": int(ln.get("t", 0)), "text": str(ln.get("text", ""))[:500], "device": device}) + "\n")
    # trim
    rows = f.read_text().splitlines()
    if len(rows) > KEEP_ACTIVITY * 1.2:
        f.write_text("\n".join(rows[-KEEP_ACTIVITY:]) + "\n")
    return web.json_response({"ok": True})


async def sync_activity_get(request: web.Request):
    key, name = req_key(request)
    if not key:
        return web.json_response({"error": "bad key"}, status=401)
    f = account_dir(key) / "activity.jsonl"
    rows = []
    if f.exists():
        for ln in f.read_text().splitlines()[-int(request.query.get("limit", "400")):]:
            try:
                rows.append(json.loads(ln))
            except ValueError:
                pass
    rows.sort(key=lambda r: r.get("t", 0), reverse=True)
    return web.json_response({"lines": rows})


async def sync_run_post(request: web.Request):
    key, name = req_key(request)
    if not key:
        return web.json_response({"error": "bad key"}, status=401)
    data = await request.json()
    rid = safe(data.get("id", ""))
    device = safe(data.get("device", "phone"))
    d = account_dir(key) / "runs" / f"{device}__{rid}"
    (d / "img").mkdir(parents=True, exist_ok=True)
    meta = data.get("meta") or {}
    meta["device"] = str(data.get("device", "phone"))[:60]
    meta["id"] = rid
    meta["synced"] = time.time()
    (d / "meta.json").write_text(json.dumps(meta))
    entries = data.get("entries") or []
    (d / "log.jsonl").write_text("".join(json.dumps(e) + "\n" for e in entries[-3000:]))
    # prune old runs
    runs = sorted((account_dir(key) / "runs").iterdir(), key=lambda p: p.stat().st_mtime, reverse=True)
    for old in runs[KEEP_RUNS:]:
        shutil.rmtree(old, ignore_errors=True)
    have = sorted(p.name for p in (d / "img").glob("*.jpg"))
    return web.json_response({"ok": True, "have_imgs": have})


async def sync_img_put(request: web.Request):
    key, name = req_key(request)
    if not key:
        return web.json_response({"error": "bad key"}, status=401)
    device, rid, img = (request.match_info[k] for k in ("device", "run", "img"))
    if not all(SAFE.match(x) for x in (device, rid, img)) or not img.endswith(".jpg"):
        return web.json_response({"error": "bad name"}, status=400)
    body = await request.read()
    if len(body) > MAX_IMG:
        return web.json_response({"error": "too big"}, status=413)
    d = account_dir(key) / "runs" / f"{device}__{rid}" / "img"
    if not d.parent.exists():
        return web.json_response({"error": "upload the run first"}, status=404)
    d.mkdir(exist_ok=True)
    (d / img).write_bytes(body)
    return web.json_response({"ok": True})


async def sync_runs_get(request: web.Request):
    key, name = req_key(request)
    if not key:
        return web.json_response({"error": "bad key"}, status=401)
    root = account_dir(key) / "runs"
    out = []
    if root.exists():
        for d in root.iterdir():
            try:
                m = json.loads((d / "meta.json").read_text())
            except Exception:
                continue
            m["folder"] = d.name
            out.append(m)
    out.sort(key=lambda m: m.get("started", 0), reverse=True)
    return web.json_response({"runs": out})


async def sync_run_get(request: web.Request):
    key, name = req_key(request)
    if not key:
        return web.json_response({"error": "bad key"}, status=401)
    folder = request.match_info["folder"]
    if not SAFE.match(folder.replace("__", "_")):
        return web.json_response({"error": "bad name"}, status=400)
    d = account_dir(key) / "runs" / folder
    if not d.exists():
        return web.json_response({"error": "not found"}, status=404)
    entries = []
    for ln in (d / "log.jsonl").read_text().splitlines():
        try:
            entries.append(json.loads(ln))
        except ValueError:
            pass
    meta = json.loads((d / "meta.json").read_text())
    return web.json_response({"meta": meta, "entries": entries})


async def sync_img_get(request: web.Request):
    key, name = req_key(request)
    if not key:
        return web.Response(status=401)
    folder, img = request.match_info["folder"], request.match_info["img"]
    if not SAFE.match(folder.replace("__", "_")) or not SAFE.match(img):
        return web.Response(status=400)
    f = account_dir(key) / "runs" / folder / "img" / img
    if not f.exists():
        return web.Response(status=404)
    return web.FileResponse(f, headers={"Cache-Control": "private, max-age=86400"})


async def sync_status(request: web.Request):
    """Who is connected with this account right now (for the app's take-over check)."""
    key, name = req_key(request)
    if not key:
        return web.json_response({"error": "bad key"}, status=401)
    p = phones.get(key)
    online = p is not None and not p["ws"].closed
    return web.json_response({
        "name": name,
        "online": online,
        "device": p["device"] if online else "",
        "connected_for_s": int(time.time() - p["since"]) if online else 0,
    })

# ---------- status + admin ----------

async def status(_request: web.Request):
    return web.json_response({"phones_online": len(phones), "users": len(users) + 1})


def user_row(key: str, name: str, created):
    p = phones.get(key)
    return {
        "name": name,
        "key": key,
        "created": created,
        "online": p is not None and not p["ws"].closed,
        "connected_for_s": int(time.time() - p["since"]) if p else 0,
        "builtin": name == "admin" and key == ADMIN_KEY,
        "pw_default": users.get(key, {}).get("pw_default", True),
    }


async def api_users(request: web.Request):
    if not is_admin(request):
        return web.json_response({"error": "admin key required"}, status=401)
    rows = [user_row(ADMIN_KEY, "admin", None)]
    rows += [user_row(k, u["name"], u["created"]) for k, u in sorted(users.items(), key=lambda kv: kv[1]["created"])]
    return web.json_response({"users": rows})


async def api_create(request: web.Request):
    if not is_admin(request):
        return web.json_response({"error": "admin key required"}, status=401)
    try:
        data = await request.json()
    except Exception:
        data = {}
    name = str(data.get("name", "")).strip()[:40]
    if not name:
        return web.json_response({"error": "Enter a name."}, status=400)
    if name.lower() == "admin" or any(u["name"].lower() == name.lower() for u in users.values()):
        return web.json_response({"error": "That name is already used."}, status=400)
    key = secrets.token_urlsafe(24)
    users[key] = {"name": name, "created": time.time()}
    set_password(users[key], DEFAULT_PASSWORD)
    save_users()
    log.info("user created: %s", name)
    return web.json_response({"name": name, "key": key})


async def api_login(request: web.Request):
    """Phone app sign-in for a server user: name + password. Returns the user's key."""
    try:
        data = await request.json()
    except Exception:
        data = {}
    key, u = find_user(str(data.get("name", "")))
    if u is None or not check_password(u, str(data.get("password", ""))):
        await asyncio.sleep(1)  # slow down guessing
        return web.json_response({"error": "wrong name or password"}, status=401)
    return web.json_response({"name": u["name"], "key": key, "pw_default": u.get("pw_default", "pw_hash" not in u)})


async def api_password(request: web.Request):
    """A server user changes their own password (needs the current one)."""
    try:
        data = await request.json()
    except Exception:
        data = {}
    key, u = find_user(str(data.get("name", "")))
    if u is None or not check_password(u, str(data.get("old", ""))):
        await asyncio.sleep(1)
        return web.json_response({"error": "The current password is wrong."}, status=401)
    new = str(data.get("new", ""))
    if len(new) < 4:
        return web.json_response({"error": "The new password must have at least 4 characters."}, status=400)
    set_password(u, new)
    save_users()
    return web.json_response({"ok": True})


async def api_reset(request: web.Request):
    if not is_admin(request):
        return web.json_response({"error": "admin key required"}, status=401)
    u = users.get(request.match_info.get("key", ""))
    if u is None:
        return web.json_response({"error": "No such user."}, status=404)
    set_password(u, DEFAULT_PASSWORD)
    save_users()
    return web.json_response({"ok": True})


async def api_delete(request: web.Request):
    if not is_admin(request):
        return web.json_response({"error": "admin key required"}, status=401)
    key = request.match_info.get("key", "")
    u = users.pop(key, None)
    if u is None:
        return web.json_response({"error": "No such user (the built-in admin cannot be deleted)."}, status=404)
    save_users()
    p = phones.pop(key, None)
    if p is not None and not p["ws"].closed:
        await p["ws"].close(message=b"user deleted")
    shutil.rmtree(account_dir(key), ignore_errors=True)
    log.info("user deleted: %s", u["name"])
    return web.json_response({"deleted": u["name"]})


ADMIN_HTML = """<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Phone MCP — Users</title>
<style>
 :root{color-scheme:dark}
 body{margin:0;font:15px/1.45 system-ui,-apple-system,Segoe UI,Roboto,sans-serif;background:#101418;color:#e8edf2}
 main{max-width:720px;margin:0 auto;padding:20px 16px 60px}
 h1{font-size:22px;margin:4px 0 2px} p.sub{color:#9aa7b3;margin:0 0 18px}
 .card{background:#182028;border:1px solid #26313c;border-radius:12px;padding:14px;margin:12px 0}
 input{width:100%;box-sizing:border-box;padding:11px 12px;border-radius:9px;border:1px solid #34414d;background:#0d1115;color:#e8edf2;font-size:15px}
 button{padding:10px 14px;border-radius:9px;border:0;background:#2f81f7;color:#fff;font-weight:600;font-size:14px;cursor:pointer}
 button.ghost{background:#26313c} button.danger{background:#5a1d22;color:#ffb3b8}
 .row{display:flex;gap:8px;align-items:center} .row input{flex:1}
 .user{border-top:1px solid #26313c;padding:12px 0} .user:first-child{border-top:0}
 .name{font-weight:650} .dot{display:inline-block;width:9px;height:9px;border-radius:50%;margin-right:6px;background:#56606a}
 .on{background:#3fb950} .meta{color:#9aa7b3;font-size:13px}
 code{display:block;word-break:break-all;background:#0d1115;border:1px solid #26313c;border-radius:8px;padding:8px 10px;margin:6px 0;font-size:13px;color:#7fdbff}
 .btns{display:flex;gap:6px;flex-wrap:wrap;margin-top:6px} .err{color:#ff8a8a;min-height:1.2em;margin-top:6px}
 .hidden{display:none}
</style></head><body><main>
<h1>Phone MCP users</h1>
<p class="sub">Each user signs in to the Phone MCP app with their name and password (new users start with <b>1234</b>). Their permanent key comes from the server: it can't be changed — only deleted with the user.</p>

<div id="login" class="card">
 <div class="row"><input id="adminKey" type="password" placeholder="Admin key (RELAY_KEY from .env)" autocomplete="current-password">
 <button onclick="signIn()">Sign in</button></div>
 <div id="loginErr" class="err"></div>
</div>

<div id="app" class="hidden">
 <div class="card">
  <div class="row"><input id="newName" placeholder="New user's name" maxlength="40">
  <button onclick="createUser()">Create user</button></div>
  <div id="createErr" class="err"></div>
 </div>
 <div class="card" id="list"></div>
 <div class="row"><button class="ghost" onclick="load()">Refresh</button>
 <button class="ghost" onclick="signOut()">Sign out</button></div>
</div>
</main>
<script>
let KEY = "";
try { KEY = sessionStorage.getItem("pmcp_admin") || ""; } catch (e) {}
const host = location.origin;
const $ = id => document.getElementById(id);

async function api(path, opts = {}) {
  opts.headers = Object.assign({"X-Admin-Key": KEY, "Content-Type": "application/json"}, opts.headers || {});
  const r = await fetch(path, opts);
  const j = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error(j.error || ("HTTP " + r.status));
  return j;
}
async function signIn() {
  KEY = $("adminKey").value.trim();
  try { await load(); try { sessionStorage.setItem("pmcp_admin", KEY); } catch (e) {} }
  catch (e) { $("loginErr").textContent = "Wrong admin key."; }
}
function signOut() { KEY = ""; try { sessionStorage.removeItem("pmcp_admin"); } catch (e) {} show(false); }
function show(on) { $("login").classList.toggle("hidden", on); $("app").classList.toggle("hidden", !on); }
function esc(s) { return String(s).replace(/[&<>"]/g, c => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;"}[c])); }
function copy(t, btn) { navigator.clipboard.writeText(t).then(() => { const o = btn.textContent; btn.textContent = "Copied"; setTimeout(() => btn.textContent = o, 1200); }); }
function ago(s) { if (!s) return ""; const m = Math.floor(s / 60); return m < 60 ? m + " min" : Math.floor(m / 60) + " h " + (m % 60) + " min"; }

async function load() {
  const j = await api("/api/users");
  show(true);
  $("list").innerHTML = j.users.map(u => {
    const conn = host + "/" + u.key + "/mcp";
    return `<div class="user">
      <div><span class="dot ${u.online ? "on" : ""}"></span><span class="name">${esc(u.name)}</span>
      <span class="meta"> · ${u.online ? "phone online " + ago(u.connected_for_s) : "phone offline"}${u.builtin ? " · built-in (key is in .env)" : ""}</span></div>
      <div class="meta">${u.builtin ? "Phone app: sign in as the local admin, key below in Settings" : "Phone app sign-in: <b>" + esc(u.name) + "</b> · password " + (u.pw_default ? "<b>1234</b> (default)" : "changed by user")}</div>
      <div class="meta">Key (permanent):</div><code>${esc(u.key)}</code>
      <div class="meta">Claude connector URL:</div><code>${esc(conn)}</code>
      <div class="btns">
        <button class="ghost" onclick='copy(${JSON.stringify(u.key)}, this)'>Copy key</button>
        <button class="ghost" onclick='copy(${JSON.stringify(conn)}, this)'>Copy connector URL</button>
        ${u.builtin ? "" : `<button class="ghost" onclick='resetPw(${JSON.stringify(u.key)}, ${JSON.stringify(u.name)})'>Reset password to 1234</button>`}
        ${u.builtin ? "" : `<button class="danger" onclick='del(${JSON.stringify(u.key)}, ${JSON.stringify(u.name)})'>Delete</button>`}
      </div></div>`;
  }).join("");
}
async function createUser() {
  $("createErr").textContent = "";
  const name = $("newName").value.trim();
  try { await api("/api/users", {method: "POST", body: JSON.stringify({name})}); $("newName").value = ""; await load(); }
  catch (e) { $("createErr").textContent = e.message; }
}
async function resetPw(key, name) {
  if (!confirm("Reset " + name + "'s password to 1234?")) return;
  try { await api("/api/users/" + encodeURIComponent(key) + "/reset", {method: "POST"}); await load(); }
  catch (e) { alert(e.message); }
}
async function del(key, name) {
  if (!confirm("Delete " + name + "? Their phone and Claude connector stop working at once. This can't be undone.")) return;
  try { await api("/api/users/" + encodeURIComponent(key), {method: "DELETE"}); await load(); }
  catch (e) { alert(e.message); }
}
if (KEY) load().catch(() => show(false));
</script></body></html>"""


async def admin_page(_request: web.Request):
    return web.Response(text=ADMIN_HTML, content_type="text/html",
                        headers={"Cache-Control": "no-store", "X-Frame-Options": "DENY",
                                 "Referrer-Policy": "no-referrer"})



VIEW_HTML = """<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Phone MCP — account</title>
<style>
 :root{--bg:#FFF7EE;--card:#fff;--text:#2D2A32;--muted:#6E6878;--line:#F0E4D7;--teal:#14A38B;--tealsoft:#E2F6F1;--tealon:#0E7A68;--coral:#F0654A;--coralsoft:#FDE8E3;--sun:#FFF1CF;--green:#1E9E6A;--amber:#B7791F}
 html.dark{--bg:#15171C;--card:#22262E;--text:#ECEAF0;--muted:#A7A2B0;--line:#2E333C;--teal:#22B89C;--tealsoft:#183A35;--tealon:#8BE8D5;--coral:#FF7A5E;--coralsoft:#3A221E;--sun:#3A3220;--green:#4CD39A;--amber:#F2B84B}
 body{margin:0;background:var(--bg);color:var(--text);font:15px/1.45 system-ui,-apple-system,Roboto,sans-serif}
 main{max-width:760px;margin:0 auto;padding:12px 14px 40px}
 .card{background:var(--card);border-radius:20px;padding:14px 16px;margin:10px 0;box-shadow:0 1px 3px rgba(0,0,0,.06)}
 .muted{color:var(--muted);font-size:13px} .row{display:flex;gap:8px;align-items:center;flex-wrap:wrap}
 .chip{border:0;border-radius:999px;padding:8px 14px;background:var(--tealsoft);color:var(--tealon);font-weight:600;font-size:14px}
 .chip.on{background:var(--teal);color:#fff}
 .dev{display:inline-block;border-radius:999px;padding:2px 9px;font-size:12px;background:var(--sun);margin-right:6px}
 .line{padding:7px 0;border-top:1px solid var(--line);font-size:14px} .line:first-child{border-top:0}
 .t{color:var(--muted);font-size:12px;margin-right:6px;font-variant-numeric:tabular-nums}
 .run{cursor:pointer} .run b{font-size:15px}
 .err{color:var(--coral)} .ok{color:var(--green)}
 .entry{border-top:1px solid var(--line);padding:9px 0} .entry:first-child{border-top:0}
 .entry img{display:block;max-width:180px;border-radius:12px;margin-top:6px;border:1px solid var(--line)}
 .kind{font-size:11px;text-transform:uppercase;letter-spacing:.04em;border-radius:6px;padding:1px 6px;background:var(--tealsoft);color:var(--tealon);margin-right:6px}
 .kind.issue,.kind.stop{background:var(--coralsoft);color:var(--coral)} .kind.summary{background:var(--sun);color:var(--amber)}
 pre{white-space:pre-wrap;word-break:break-word;margin:4px 0 0;font:13px/1.4 ui-monospace,monospace;color:var(--muted)}
 #big{position:fixed;inset:0;background:rgba(0,0,0,.85);display:none;align-items:center;justify-content:center;z-index:9}
 #big img{max-width:96vw;max-height:92vh;border-radius:12px}
 .empty{text-align:center;padding:30px 10px;color:var(--muted)}
</style></head><body><main>
<div id="who" class="muted"></div>
<div id="activity"></div>
<div id="runs"></div>
<div id="big" onclick="this.style.display='none'"><img id="bigimg"></div>
</main>
<script>
const P = new URLSearchParams(location.hash.slice(1));
const KEY = P.get("k") || "";
const TAB = P.get("tab") || "activity";
const theme = P.get("theme") || "system";
if (theme === "dark" || (theme === "system" && matchMedia("(prefers-color-scheme: dark)").matches)) document.documentElement.classList.add("dark");
const $ = id => document.getElementById(id);
const esc = s => String(s ?? "").replace(/[&<>"]/g, c => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;"}[c]));
const fmt = t => { const d = new Date(t); const now = new Date();
  const same = d.toDateString() === now.toDateString();
  return (same ? "" : d.toLocaleDateString([], {month:"short", day:"numeric"}) + " ") + d.toLocaleTimeString([], {hour:"2-digit", minute:"2-digit"}); };
async function api(path) {
  const r = await fetch(path, {headers: {"X-Key": KEY}});
  if (!r.ok) throw new Error("HTTP " + r.status);
  return r.json();
}
const imgCache = {};
async function imgUrl(folder, name) {
  const k = folder + "/" + name;
  if (!imgCache[k]) imgCache[k] = fetch("/api/sync/img/" + encodeURIComponent(folder) + "/" + encodeURIComponent(name), {headers: {"X-Key": KEY}})
    .then(r => r.ok ? r.blob() : null).then(b => b ? URL.createObjectURL(b) : "");
  return imgCache[k];
}
async function status() {
  try { const s = await api("/api/sync/status");
    $("who").innerHTML = "Account <b>" + esc(s.name) + "</b> · " + (s.online ? "🟢 running on <b>" + esc(s.device) + "</b>" : "⚪ no phone running it now");
  } catch (e) { $("who").textContent = "Can't reach the server (" + e.message + ")"; }
}

let devFilter = "all";
async function loadActivity() {
  const j = await api("/api/sync/activity?limit=600");
  const devs = [...new Set(j.lines.map(l => l.device))];
  let h = "";
  if (devs.length > 1) h += '<div class="row" style="margin:8px 0">' + ["all", ...devs].map(d =>
    `<button class="chip ${d === devFilter ? "on" : ""}" onclick='devFilter=${JSON.stringify(d)};loadActivity()'>${d === "all" ? "All phones" : esc(d)}</button>`).join("") + "</div>";
  const rows = j.lines.filter(l => devFilter === "all" || l.device === devFilter);
  h += '<div class="card">' + (rows.length ? rows.map(l =>
    `<div class="line"><span class="t">${fmt(l.t)}</span>${devs.length > 1 ? '<span class="dev">' + esc(l.device) + "</span>" : ""}${esc(l.text)}</div>`).join("")
    : '<div class="empty">No activity yet. It appears here from every phone signed in to this account.</div>') + "</div>";
  $("activity").innerHTML = h;
}

let openRun = null, filter = "all";
async function loadRuns() {
  if (openRun) return showRun(openRun);
  const j = await api("/api/sync/runs");
  $("runs").innerHTML = j.runs.length ? j.runs.map(r => `
    <div class="card run" onclick='showRun(${JSON.stringify(r.folder)})'>
      <div class="row"><b>${esc(r.name || "Run " + r.id)}</b></div>
      <div class="muted"><span class="dev">${esc(r.device)}</span>${fmt(r.started)} · ${r.actions || 0} actions · ${r.screens || 0} screenshots
       ${r.errors ? ' · <span class="err">' + r.errors + " problems</span>" : ""}${r.stopped ? ' · <span class="err">stopped</span>' : ""}</div>
      ${r.summary ? '<pre>' + esc(String(r.summary).slice(0, 300)) + "</pre>" : ""}
    </div>`).join("") : '<div class="card empty">No run logs yet. Runs from every phone on this account appear here.</div>';
}
async function showRun(folder) {
  openRun = folder;
  const j = await api("/api/sync/run/" + encodeURIComponent(folder));
  const es = j.entries.filter(e => filter === "all" || (filter === "errors" ? (e.error || e.kind === "issue") :
    filter === "screens" ? !!e.img : e.kind === filter));
  const chips = [["all","All"],["action","Actions"],["errors","Problems"],["screens","Screenshots"],["summary","Summary"]];
  $("runs").innerHTML = `<div class="row" style="margin:6px 0"><button class="chip" onclick="openRun=null;loadRuns()">← All runs</button>
    ${chips.map(([k,t]) => `<button class="chip ${k === filter ? "on" : ""}" onclick='filter=${JSON.stringify(k)};showRun(openRun)'>${t}</button>`).join("")}</div>
    <div class="card"><b>${esc(j.meta.name || "Run " + j.meta.id)}</b><div class="muted"><span class="dev">${esc(j.meta.device)}</span>${fmt(j.meta.started)}</div></div>
    <div class="card">${es.length ? es.map(e => `<div class="entry">
      <span class="kind ${esc(e.kind)}">${esc(e.kind)}</span><b>${esc(e.tool)}</b> <span class="t">${fmt(e.t)}${e.ms ? " · " + e.ms + " ms" : ""}</span>
      ${e.error ? '<span class="err"> error</span>' : ""}
      ${e.args && Object.keys(e.args).length ? "<pre>" + esc(JSON.stringify(e.args)) + "</pre>" : ""}
      ${e.text ? "<pre>" + esc(String(e.text).slice(0, 600)) + "</pre>" : ""}
      ${e.img ? `<img data-f="${esc(folder)}" data-n="${esc(e.img.split("/").pop())}" alt="screenshot">` : ""}
    </div>`).join("") : '<div class="empty">Nothing here.</div>'}</div>`;
  document.querySelectorAll("img[data-f]").forEach(async im => {
    im.src = await imgUrl(im.dataset.f, im.dataset.n);
    im.onclick = () => { $("bigimg").src = im.src; $("big").style.display = "flex"; };
  });
}
async function tick() {
  status();
  try { if (TAB === "activity") await loadActivity(); else if (!openRun) await loadRuns(); }
  catch (e) { (TAB === "activity" ? $("activity") : $("runs")).innerHTML = '<div class="card empty">Can\\'t load: ' + esc(e.message) + "</div>"; }
}
if (TAB === "runs") loadRuns();
tick(); setInterval(tick, 10000);
</script></body></html>"""


async def view_page(_request: web.Request):
    return web.Response(text=VIEW_HTML, content_type="text/html",
                        headers={"Cache-Control": "no-store", "Referrer-Policy": "no-referrer"})


async def not_found(_request: web.Request):
    return web.Response(status=404, text="Not found")


def main():
    if not ADMIN_KEY or len(ADMIN_KEY) < 16:
        raise SystemExit("Set RELAY_KEY in .env to a random string of at least 16 characters.")
    load_users()
    app = web.Application(client_max_size=8 * 1024 * 1024)
    app.router.add_get("/phone", phone_ws)
    app.router.add_get("/status", status)
    app.router.add_get("/admin", admin_page)
    app.router.add_get("/api/users", api_users)
    app.router.add_post("/api/users", api_create)
    app.router.add_post("/api/login", api_login)
    app.router.add_post("/api/password", api_password)
    app.router.add_post("/api/users/{key}/reset", api_reset)
    app.router.add_delete("/api/users/{key}", api_delete)
    app.router.add_post("/api/sync/activity", sync_activity_post)
    app.router.add_get("/api/sync/activity", sync_activity_get)
    app.router.add_post("/api/sync/run", sync_run_post)
    app.router.add_put("/api/sync/img/{device}/{run}/{img}", sync_img_put)
    app.router.add_get("/api/sync/runs", sync_runs_get)
    app.router.add_get("/api/sync/run/{folder}", sync_run_get)
    app.router.add_get("/api/sync/img/{folder}/{img}", sync_img_get)
    app.router.add_get("/api/sync/status", sync_status)
    app.router.add_get("/view", view_page)
    app.router.add_route("*", "/{key}/mcp", mcp)
    app.router.add_route("*", "/{key}/mcp/", mcp)
    app.router.add_route("*", "/{tail:.*}", not_found)
    log.info("relay listening on :%d with %d users", PORT, len(users) + 1)
    web.run_app(app, host="0.0.0.0", port=PORT, access_log=None)


if __name__ == "__main__":
    main()
