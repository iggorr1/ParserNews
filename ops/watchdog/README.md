# Outside-the-server site watchdog

`DispatchHealthMonitor` (in the app) answers *"the pipeline is alive but silent"*. It cannot answer
*"the server is gone"*, because it dies with it: a power cut takes the app, the Cloudflare tunnel
and Tailscale down together, so nothing on the server is left to raise a hand. On 2026-11-25 the
host was unreachable for over an hour and nothing reported it.

`site-watchdog.ps1` runs on a **different machine** and closes that gap.

## What it does

Every run it probes `https://parsernews.wwwho.lol/login` and lands in one of three states:

| State | Condition | Action |
|---|---|---|
| healthy | any HTTP reply below 500 | clears the outage, sends a recovery message if one was reported |
| unknown | site unreachable **and** this machine cannot reach the internet either | logs it, changes nothing, stays quiet |
| outage | site unreachable while this machine is online | alerts once past the grace period |

The `unknown` state is the one that earns its keep. A power cut usually takes the router down with
the server, so a checker that cannot see the internet knows nothing about the server — without this
distinction it would blame the server for its own blindness and page on every local network blip.

Any reply below 500 counts as alive, including the `302`/`401` Spring Security returns without
credentials — those prove the app is serving. `5xx` covers both the app failing and Cloudflare's
`52x`/`53x` "origin unreachable".

## Install

**Not installed anywhere yet** — by choice. It must not run on the developer's own desktop, so a
host still has to be picked for it. The only hard requirement is that it be a machine that stays up
when the server does not, and on a different power supply and internet connection; running it on
the server itself recreates the exact blind spot it exists to cover.

To register it on a Windows host:

```powershell
$action = "powershell.exe -ExecutionPolicy Bypass -NoProfile -WindowStyle Hidden -File `"C:\Projects\ParserNews\ops\watchdog\site-watchdog.ps1`""
schtasks /Create /TN "ParserNews site watchdog" /TR $action /SC MINUTE /MO 5 /RL LIMITED /F
```

The task runs as the logged-on user, so it only fires while that user is signed in. That is fine
for a desktop; on a machine that should watch unattended, give the task stored credentials and tick
"run whether user is logged on or not".

## Credentials

Read at send time from the repository's **gitignored** `.env`, via `TELEGRAM_BOT_TOKEN` and
`TELEGRAM_CHAT_ID` — the same pair the app uses. Nothing secret is written to this folder, to the
state file or to the log, and a token appearing in an API error is redacted before logging. Point
`-EnvFile` elsewhere if the file lives somewhere else.

## State and log

Both under `%LOCALAPPDATA%\ParserNewsWatchdog`:

- `state.json` — when the current outage began, whether it has been reported, when last reported.
  Safe to delete; a corrupt file is discarded with a log line rather than wedging the watchdog.
- `watchdog.log` — one line per run, trimmed to the last 2000 lines once it passes 1 MB.

## Tuning

| Parameter | Default | Notes |
|---|---|---|
| `-DownAfterMinutes` | 15 | grace period, absorbs deploys and restarts |
| `-RepeatHours` | 6 | reminder while an outage continues; `0` disables |
| `-TimeoutSec` | 20 | per request |
| `-Url` | the login page | must answer without credentials |
| `-ConnectivityUrl` | Cloudflare's trace endpoint | reference used to detect *our own* loss of internet |
| `-WhatIfNotify` | off | run a check and print the message instead of sending it |

A dry run is the way to check changes without messaging anyone:

```powershell
powershell -ExecutionPolicy Bypass -File ops\watchdog\site-watchdog.ps1 -WhatIfNotify -DownAfterMinutes 0
```

## Note for editors

Keep the file saved as **UTF-8 with BOM**. Windows PowerShell 5.1 reads a BOM-less script as ANSI,
which corrupts the Russian message strings into a syntax error.
