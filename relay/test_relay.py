"""CI test: start a fake phone, send MCP requests through the relay, check answers."""
import asyncio
import json
import os

import aiohttp

BASE = "http://127.0.0.1:7070"
KEY = os.environ["RELAY_KEY"]


async def fake_phone(ready: asyncio.Event):
    async with aiohttp.ClientSession() as s:
        async with s.ws_connect(f"{BASE}/phone?key={KEY}") as ws:
            ready.set()
            async for msg in ws:
                data = json.loads(msg.data)
                req = json.loads(data["body"])
                if "id" not in req:
                    await ws.send_str(json.dumps({"rid": data["rid"], "status": 202, "body": ""}))
                    continue
                reply = {"jsonrpc": "2.0", "id": req["id"], "result": {"echo": req["method"]}}
                await ws.send_str(json.dumps({"rid": data["rid"], "status": 200, "body": json.dumps(reply)}))


async def main():
    ready = asyncio.Event()
    phone = asyncio.create_task(fake_phone(ready))
    await asyncio.wait_for(ready.wait(), 5)
    async with aiohttp.ClientSession() as s:
        async with s.get(f"{BASE}/status") as r:
            st = await r.json()
            assert st["phone_online"], st
        async with s.post(f"{BASE}/{KEY}/mcp", json={"jsonrpc": "2.0", "id": 1, "method": "initialize"}) as r:
            assert r.status == 200, r.status
            body = await r.json()
            assert body["result"]["echo"] == "initialize", body
        async with s.post(f"{BASE}/{KEY}/mcp", json={"jsonrpc": "2.0", "method": "notifications/initialized"}) as r:
            assert r.status == 202, r.status
        async with s.post(f"{BASE}/wrongkey/mcp", json={"jsonrpc": "2.0", "id": 2, "method": "x"}) as r:
            assert r.status == 404, r.status
        async with s.ws_connect(f"{BASE}/phone?key=bad") as ws:
            pass
    phone.cancel()
    print("relay test OK")


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except aiohttp.WSServerHandshakeError as e:
        # expected for the bad-key connect at the end
        if e.status == 403:
            print("relay test OK")
        else:
            raise
