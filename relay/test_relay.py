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

        # a second phone on the same account is refused unless it takes over
        async with s.ws_connect(f"{BASE}/phone?key={ali}&device=Phone2") as ws2:
            m = await ws2.receive()
            assert m.type in (aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.CLOSED) and "in use" in (m.extra or ""), m

        # shared logs
        hk = {"X-Key": ali}
        async with s.post(f"{BASE}/api/sync/activity", json={"device": "Phone 1", "lines": [{"t": 1, "text": "hello"}]}, headers=hk) as r:
            assert r.status == 200, await r.text()
        async with s.get(f"{BASE}/api/sync/activity", headers=hk) as r:
            assert (await r.json())["lines"][0]["text"] == "hello"
        async with s.get(f"{BASE}/api/sync/activity", headers={"X-Key": ADMIN}) as r:
            assert (await r.json())["lines"] == []  # other account sees nothing
        run = {"device": "Phone 1", "id": "20261227-100000", "meta": {"name": "Test", "started": 5, "actions": 1},
               "entries": [{"n": 1, "kind": "action", "tool": "tap", "img": "img/0001.jpg"}]}
        async with s.post(f"{BASE}/api/sync/run", json=run, headers=hk) as r:
            assert r.status == 200 and (await r.json())["have_imgs"] == []
        async with s.put(f"{BASE}/api/sync/img/Phone_1/20261227-100000/0001.jpg", data=b"\xff\xd8jpeg", headers=hk) as r:
            assert r.status == 200, await r.text()
        async with s.get(f"{BASE}/api/sync/runs", headers=hk) as r:
            runs = (await r.json())["runs"]
            assert runs[0]["name"] == "Test" and runs[0]["folder"] == "Phone_1__20261227-100000", runs
        async with s.get(f"{BASE}/api/sync/run/Phone_1__20261227-100000", headers=hk) as r:
            assert (await r.json())["entries"][0]["tool"] == "tap"
        async with s.get(f"{BASE}/api/sync/img/Phone_1__20261227-100000/0001.jpg", headers=hk) as r:
            assert r.status == 200 and await r.read() == b"\xff\xd8jpeg"
        async with s.get(f"{BASE}/api/sync/status", headers=hk) as r:
            st = await r.json()
            assert st["online"] and st["name"] == "Ali", st
        async with s.get(f"{BASE}/api/sync/runs", headers={"X-Key": "nope"}) as r:
            assert r.status == 401
        async with s.get(f"{BASE}/view") as r:
            assert r.status == 200 and "Phone MCP" in await r.text()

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
