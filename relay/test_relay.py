"""CI test: users, per-user routing, fake phones, admin API."""
import asyncio
import json
import os

import aiohttp

BASE = "http://127.0.0.1:7070"
ADMIN = os.environ["RELAY_KEY"]


async def fake_phone(key: str, tag: str, ready: asyncio.Event):
    async with aiohttp.ClientSession() as s:
        async with s.ws_connect(f"{BASE}/phone?key={key}") as ws:
            ready.set()
            async for msg in ws:
                data = json.loads(msg.data)
                req = json.loads(data["body"])
                if "id" not in req:
                    await ws.send_str(json.dumps({"rid": data["rid"], "status": 202, "body": ""}))
                    continue
                reply = {"jsonrpc": "2.0", "id": req["id"], "result": {"phone": tag, "echo": req["method"]}}
                await ws.send_str(json.dumps({"rid": data["rid"], "status": 200, "body": json.dumps(reply)}))


async def main():
    h = {"X-Admin-Key": ADMIN}
    async with aiohttp.ClientSession() as s:
        async with s.get(f"{BASE}/api/users") as r:
            assert r.status == 401, r.status
        async with s.post(f"{BASE}/api/users", json={"name": "Ali"}, headers=h) as r:
            assert r.status == 200, await r.text()
            ali = (await r.json())["key"]
        async with s.post(f"{BASE}/api/users", json={"name": "ali"}, headers=h) as r:
            assert r.status == 400, r.status  # duplicate name
        async with s.get(f"{BASE}/admin") as r:
            assert r.status == 200 and "Phone MCP users" in await r.text()

        async with s.post(f"{BASE}/api/login", json={"name": "ALI", "password": "1234"}) as r:
            j = await r.json()
            assert r.status == 200 and j["name"] == "Ali" and j["key"] == ali and j["pw_default"], j
        async with s.post(f"{BASE}/api/login", json={"name": "Ali", "password": "nope"}) as r:
            assert r.status == 401, r.status
        async with s.post(f"{BASE}/api/password", json={"name": "Ali", "old": "1234", "new": "sunny7"}) as r:
            assert r.status == 200, await r.text()
        async with s.post(f"{BASE}/api/login", json={"name": "Ali", "password": "1234"}) as r:
            assert r.status == 401, r.status
        async with s.post(f"{BASE}/api/login", json={"name": "Ali", "password": "sunny7"}) as r:
            assert r.status == 200 and (await r.json())["key"] == ali
        async with s.post(f"{BASE}/api/users/{ali}/reset", headers=h) as r:
            assert r.status == 200
        async with s.post(f"{BASE}/api/login", json={"name": "Ali", "password": "1234"}) as r:
            assert r.status == 200

        r1, r2 = asyncio.Event(), asyncio.Event()
        p1 = asyncio.create_task(fake_phone(ADMIN, "admin-phone", r1))
        p2 = asyncio.create_task(fake_phone(ali, "ali-phone", r2))
        await asyncio.wait_for(asyncio.gather(r1.wait(), r2.wait()), 5)

        async with s.post(f"{BASE}/{ali}/mcp", json={"jsonrpc": "2.0", "id": 1, "method": "initialize"}) as r:
            assert (await r.json())["result"]["phone"] == "ali-phone"
        async with s.post(f"{BASE}/{ADMIN}/mcp", json={"jsonrpc": "2.0", "id": 2, "method": "tools/list"}) as r:
            assert (await r.json())["result"]["phone"] == "admin-phone"
        async with s.post(f"{BASE}/{ali}/mcp", json={"jsonrpc": "2.0", "method": "notifications/initialized"}) as r:
            assert r.status == 202, r.status
        async with s.post(f"{BASE}/wrongkey/mcp", json={"jsonrpc": "2.0", "id": 3, "method": "x"}) as r:
            assert r.status == 404, r.status

        async with s.get(f"{BASE}/api/users", headers=h) as r:
            rows = (await r.json())["users"]
            assert {u["name"] for u in rows if u["online"]} == {"admin", "Ali"}, rows

        async with s.delete(f"{BASE}/api/users/{ali}", headers=h) as r:
            assert r.status == 200, r.status
        async with s.post(f"{BASE}/{ali}/mcp", json={"jsonrpc": "2.0", "id": 4, "method": "x"}) as r:
            assert r.status == 404, r.status
        async with s.delete(f"{BASE}/api/users/{ADMIN}", headers=h) as r:
            assert r.status == 404, r.status  # built-in admin can't be deleted

        p1.cancel(); p2.cancel()
    print("relay test OK")


if __name__ == "__main__":
    asyncio.run(main())
