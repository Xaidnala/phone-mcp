# Phone MCP

An Android app that lets Claude see and control this phone through MCP. Everything runs on the phone:

- **Control:** an AccessibilityService takes screenshots, taps, swipes, types, and presses back/home. No ADB or root is needed.
- **Server:** an MCP server (Streamable HTTP) on `127.0.0.1:8765`.
- **Tunnel:** a bundled `cloudflared` quick tunnel gives a public `https://….trycloudflare.com` address. No account or domain is needed.
- **Key:** a secret key in the path, so only `https://…/<secret>/mcp` works.

## Install

1. Download the latest APK from **Releases** and install it.
2. Open Phone MCP and tap **Open accessibility settings**. Turn on **Phone MCP control**.
   If the switch is greyed out: App info → ⋮ → **Allow restricted settings**, then try again.
3. Tap **Allow unrestricted battery**.
4. Tap **Start server**, wait for ✅ Online, then tap **Copy URL**.
5. In Claude: Settings → Connectors → **Add custom connector**, paste the URL, and save.

The tunnel address changes every time the server restarts. After a restart, update the connector URL in Claude.

## Tools

`screenshot`, `describe_screen`, `tap`, `double_tap`, `long_press`, `swipe`, `type_text`, `press_key`, `open_app`, `list_apps`, `wait`.
Coordinates are pixels in the screenshot, which is 720 px wide. Action tools take `screenshot_after: true`, which returns the result in the same call.

## Build

GitHub Actions builds `cloudflared` for Android with the NDK, bundles it as `libcloudflared.so`, builds a signed release APK, and publishes it as a release on every push to `main`.

by Diaz
