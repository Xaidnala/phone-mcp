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

Log tools: `start_run`, `log_note` (note / issue / improvement / summary), `past_runs`, `run_log`, `past_screenshot`, `run_stats`.

## Login

- The app opens on a **Sign in** page. On first start it creates the user **admin** with the password **1234**. Change it under **Account → Change password**.
- Passwords are stored as salted PBKDF2-SHA256 hashes, never in plain text.
- The app locks itself after 5 minutes away, and after 5 wrong passwords it waits 60 seconds before the next try.
- The sign-in page is hidden from screenshots and the recent-apps preview. The floating Stop button keeps working while the app is locked.
- **Log out** is under Account. The last sign-in attempts are listed at the bottom of **Statistics**.

## Statistics

- After every run (when Claude logs its summary, when you press Stop, or when the next run starts) the app saves the run's statistics: duration, outcome, actions and actions per minute, errors and error rate, screenshots, taps, swipes, time spent waiting, the longest pause, issues and improvements, the last errors, and count / errors / average and longest time for every tool.
- They are saved in the run's folder (`stats.json`) and in a long-lived history that keeps up to 2000 runs, even after the run's logs and screenshots are pruned (the last 40 runs keep those).
- **Statistics** in the app shows Today / 7 days / 30 days / All time: overview, time per day, each task (for example "Tiles Survive daily"), each tool, every run, and sign-in history. **Export CSV** writes one row per run to Downloads.
- Each run also has a **Stats** button in its log.
- Claude gets the run's statistics back when it writes `log_note kind=summary`, and can call `run_stats` for one run or for totals.

## Recommended improvements

After every run the app works out recommended improvements from the run's log and statistics: how it ended (stopped, no summary), failed actions and which tool failed most, taps or swipes cancelled by the system, the same spot tapped many times in a row (a stuck screen), many Back presses, time lost in waits or long pauses, too many screenshots, a run much slower or faster than usual for the same task, the issues and improvement notes Claude logged, and a newer app version on GitHub.

- They are saved with the run's statistics and shown under **Statistics**, on each run in **run logs**, and under **Stats & tips** in a run.
- You get a phone notification with the result and the recommendations once per run. Tap it to open the run.
- Claude gets them back when it writes its summary and passes them on in its report.

## Updates

- **App updates** on the main screen shows the installed version. **Check for updates** reads the latest release of this GitHub repository. When there is a newer one, **Update now** downloads the APK and hands it to Android's installer. You confirm on the system screen.
- The first time, Android asks you to allow **Install unknown apps** for Phone MCP.
- The app checks by itself every 6 hours while it is open; switch this off with **Automatic update check**.
- If the server was running, it starts again by itself after the update.

## Run logs and the Stop button

- Every tool call is saved on the phone, grouped into runs: time, arguments, result, errors and the screenshot it took. The last 40 runs are kept.
- **Open run logs** in the app lists the runs with Claude's summary. Open a run to see each step with its screenshot, filter by Errors / Notes / Screens, tap a screenshot to see it full size, or **Export zip** to Downloads.
- A floating **Stop Claude** button sits over every app. Tap it to stop Claude: every phone action is refused until you tap **Resume**. Hold it to open the logs, drag it to move it. It hides itself while Claude taps or takes a screenshot.
- Claude can read earlier runs (`past_runs`, `run_log`, `past_screenshot`) to learn from past issues and improvement notes.
Coordinates are pixels in the screenshot, which is 720 px wide. Action tools take `screenshot_after: true`, which returns the result in the same call.

## Build

GitHub Actions builds `cloudflared` for Android with the NDK, bundles it as `libcloudflared.so`, builds a signed release APK, and publishes it as a release on every push to `main`.

by Diaz
