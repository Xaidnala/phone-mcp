"""
Phone MCP relay.

The phone keeps a WebSocket open to   wss://<host>/phone?key=KEY
Claude talks MCP over HTTPS to        https://<host>/KEY/mcp
Each Claude request is passed to the phone and its answer returned.
"""
import asyncio
import json
import logging
import os
import secrets
import time

from aiohttp import web, WSMsgType

KEY = os.environ.get("RELAY_KEY", "").strip()
PORT = int(os.environ.get("PORT", "7070"))
TIMEOUT = float(os.environ.get("REQUEST_TIMEOUT", "90"))

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
log = logging.getLogger("relay")

state = {"ws": None, "since": None, "pending": {}}


def key_ok(k: str) -> bool:
    return bool(KEY) and secrets.compare_digest(k or "", KEY)


async def phone_ws(request: web.Request):
    if not key_ok(request.query.get("key", "")):
        log.info("phone connect rejected: bad key")
        return web.Response(status=403, text="bad key")

    ws = web.WebSocketResponse(heartbeat=25, max_msg_size=32 * 1024 * 1024)
    await ws.prepare(request)

    old = state["ws"]
    if old is not None and not old.closed:
        await old.close(message=b"replaced")
    state["ws"] = ws
    state["since"] = time.time()
    log.info("phone connected from %s", request.headers.get("X-Forwarded-For", request.remote))

    try:
        async for msg in ws:
            if msg.type == WSMsgType.TEXT:
                try:
                    data = json.loads(msg.data)
                except ValueError:
                    continue
                fut = state["pending"].pop(data.get("rid"), None)
                if fut is not None and not fut.done():
                    fut.set_result(data)
            elif msg.type == WSMsgType.ERROR:
                break
    finally:
        if state["ws"] is ws:
            state["ws"] = None
            state["since"] = None
            for fut in state["pending"].values():
                if not fut.done():
                    fut.set_exception(ConnectionError("phone disconnected"))
            state["pending"].clear()
        log.info("phone disconnected")
    return ws


async def mcp(request: web.Request):
    if not key_ok(request.match_info.get("key", "")):
        return web.Response(status=404, text="Not found")

    if request.method == "GET":
        return web.Response(status=405, text="SSE stream not supported")
    if request.method in ("DELETE", "OPTIONS"):
        return web.Response(status=200, text="")

    body = await request.text()
    ws = state["ws"]
    if ws is None or ws.closed:
        log.info("MCP request but phone is offline")
        err = {"jsonrpc": "2.0", "id": None,
               "error": {"code": -32000, "message": "The phone is not connected. Open Phone MCP and start the server."}}
        try:
            mid = json.loads(body).get("id")
            err["id"] = mid
        except Exception:
            pass
        return web.json_response(err, status=503)

    rid = secrets.token_hex(8)
    fut = asyncio.get_running_loop().create_future()
    state["pending"][rid] = fut
    try:
        await ws.send_str(json.dumps({"rid": rid, "body": body}))
        data = await asyncio.wait_for(fut, TIMEOUT)
    except asyncio.TimeoutError:
        state["pending"].pop(rid, None)
        return web.json_response({"jsonrpc": "2.0", "id": None,
                                  "error": {"code": -32001, "message": "The phone took too long to answer."}},
                                 status=504)
    except Exception as e:
        state["pending"].pop(rid, None)
        return web.json_response({"jsonrpc": "2.0", "id": None,
                                  "error": {"code": -32000, "message": f"Phone error: {e}"}}, status=502)

    status = int(data.get("status", 200))
    out = data.get("body") or ""
    if status == 202 or not out:
        return web.Response(status=202)
    return web.Response(status=status, body=out.encode("utf-8"), content_type="application/json")


async def status(_request: web.Request):
    ws = state["ws"]
    online = ws is not None and not ws.closed
    return web.json_response({
        "phone_online": online,
        "connected_for_s": int(time.time() - state["since"]) if online and state["since"] else 0,
        "key_set": bool(KEY),
    })


async def not_found(_request: web.Request):
    return web.Response(status=404, text="Not found")


def main():
    if not KEY or len(KEY) < 16:
        raise SystemExit("Set RELAY_KEY in .env to a random string of at least 16 characters.")
    app = web.Application(client_max_size=8 * 1024 * 1024)
    app.router.add_get("/phone", phone_ws)
    app.router.add_get("/status", status)
    app.router.add_route("*", "/{key}/mcp", mcp)
    app.router.add_route("*", "/{key}/mcp/", mcp)
    app.router.add_route("*", "/{tail:.*}", not_found)
    log.info("relay listening on :%d", PORT)
    web.run_app(app, host="0.0.0.0", port=PORT, access_log=None)


if __name__ == "__main__":
    main()
