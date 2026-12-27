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

    old = phones.get(key)
    if old is not None and not old["ws"].closed:
        await old["ws"].close(message=b"replaced")
    ip = request.headers.get("X-Forwarded-For", request.remote or "")
    phones[key] = {"ws": ws, "since": time.time(), "ip": ip}
    log.info("phone connected: %s from %s", name, ip)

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
    app.router.add_route("*", "/{key}/mcp", mcp)
    app.router.add_route("*", "/{key}/mcp/", mcp)
    app.router.add_route("*", "/{tail:.*}", not_found)
    log.info("relay listening on :%d with %d users", PORT, len(users) + 1)
    web.run_app(app, host="0.0.0.0", port=PORT, access_log=None)


if __name__ == "__main__":
    main()
