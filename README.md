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

`screenshot`, `describe_screen`, `tap`, `double_tap`, `long_press`, `swipe`, `type_text`, `press_key`, `open_app`, `list_apps`, `wake_screen`, `wait`.

Log tools: `start_run`, `log_note` (note / issue / improvement / summary), `past_runs`, `run_log`, `past_screenshot`.

## Run logs and the Stop button

- Every tool call is saved on the phone, grouped into runs: time, arguments, result, errors and the screenshot it took. The last 40 runs are kept.
- **Open run logs** in the app lists the runs with Claude's summary. Open a run to see each step with its screenshot, filter by Errors / Notes / Screens, tap a screenshot to see it full size, or **Export zip** to Downloads.
- A floating **Stop Claude** button sits over every app. Tap it to stop Claude: every phone action is refused until you tap **Resume**. Hold it to open the logs, drag it to move it. It hides itself while Claude taps or takes a screenshot.
- Claude can read earlier runs (`past_runs`, `run_log`, `past_screenshot`) to learn from past issues and improvement notes.
Coordinates are pixels in the screenshot, which is 720 px wide. Action tools take `screenshot_after: true`, which returns the result in the same call.

## Build

GitHub Actions builds `cloudflared` for Android with the NDK, bundles it as `libcloudflared.so`, builds a signed release APK, and publishes it as a release on every push to `main`.

by Diaz
