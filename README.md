# Treadmill Chaser

**A fast, local replacement for a slow treadmill console — that turns your runs into a race.**

Treadmill Chaser is a small, fully local web dashboard that reads your treadmill's
live speed/incline and lets you **chase — or get chased by — virtual pacers and
your own past runs** around an on‑screen track. It also offers an optional
**Home Assistant tie‑in** so you can control the room's lights and media (and a
TV‑remote D‑pad) right from the treadmill screen.

No cloud. No account. Everything runs on your LAN.

---

> 📖 **New here? Read the [full install guide (INSTALL.md)](INSTALL.md)** — the
> complete start‑to‑finish how‑to, including reaching the console's developer
> screen and feeding telemetry. The quick `git clone` below is the short version.
>
> 🎥 **Demo video:** [▶ Watch the 1‑minute story](docs/media/treadmill-story.mp4) —
> the slow‑reboot problem and the local dashboard/race fix, in about a minute.

<p align="center"><img src="logo.svg" width="96" alt="Treadmill Chaser"></p>

---

## The story — from a crashing console to a race track

It started with a familiar annoyance that only got worse over time. An older
NordicTrack treadmill ran everything through its stock iFit console, and that
console had slowed to a crawl. It would **crash between runs** and refuse to come
back without a **hard reset** — switch the treadmill off (or pull the plug), then
sit through a **slow, roughly ten‑minute reboot** that kept trying to steer you
into an iFit subscription before it would let you do anything. Every workout
began with that ritual, just to reach the point where you could *walk*.

The culprit turned out to be almost funny: the console's small storage was **about
98% full of its own crash reports**, which made it slower and crash more — a loop
quietly feeding itself.

A repair call came up empty — the technician looked it over and said there was
nothing he could do. So rather than fighting or modifying the stock software, the
fix was to leave it alone and **put our own screen in front of it**. A small,
always‑on computer on the home network serves a single static web page to a
tablet mounted on the console. It reads the treadmill's live speed and incline and puts clean, instant
metrics on screen — no accounts, no cloud, and **nothing to crash back to**.
Because it's one lightweight page talking to a local server, it loads instantly
and never needs a reboot. The treadmill still does the running through its own
physical controls; this just handles the display.

Once the screen was just a local web page talking to a local server, hooking it
into **Home Assistant** was an easy win. A tight, allow‑listed control panel lets
you dim the lights, kick off "movie time," or tap an Apple‑TV‑style D‑pad without
stepping off the belt. Only the exact devices you name are reachable — the rest
of the house stays untouched.

Then came the fun part: turning the display into a **race**. Drop onto the
on‑screen oval against virtual pacers (Walk through Sprint) or load your own past
workouts. Previous runs replay at the exact pace you actually held, so you're
chasing — or being chased by — your old self in real time. Every session writes
straight to a local database with splits and automatic personal‑record detection.

Today, Treadmill Chaser bundles all four pieces — the dashboard, the live race,
the local run recorder, and the optional Home Assistant panel — built for our own
hardware, then cleaned up and made generic for any treadmill that can report its
telemetry (see **Feeding telemetry**).

---

## What it does

- **Chaser race.** Pick virtual pacers (Walk → Sprint, fully configurable) and/or
  your own saved runs, and watch yourself race them around an oval track in real
  time. Past‑run opponents replay at the exact pace you actually ran.
- **Live metrics.** Speed, distance, elapsed time, incline and elevation gain,
  updated every second from the treadmill's own telemetry.
- **Workout history.** Every run is saved to a local SQLite database with a
  time‑weighted sparkline, automatic split classification (even / negative /
  positive / variable) and per‑user personal‑record detection (1K, 1 mile, 5K,
  8K, 10K).
- **Multi‑user.** Per‑person profiles, avatars and light/dark theme.
- **Home Assistant tie‑in (optional).** A media/lighting panel and an Apple‑TV
  style D‑pad that call a tight, allow‑listed set of Home Assistant actions —
  nothing else in your home is reachable through the proxy.

> **Note:** This project is a **display + race + recorder**. It does **not** start,
> stop, or change the speed of the belt — the treadmill is always driven by its
> own physical controls. (On‑screen belt control is deliberately out of scope.)

## How it works

```
  Treadmill  ──(speed/incline)──▶  Telemetry reader  ──HTTP POST──▶  server.py
  (physical)                       (any app/device)   /ingest        │
                                                                      │ SQLite + state machine
  Browser / kiosk tablet  ◀────── serves index.html + JSON API ──────┘
     (the dashboard)                                           ▲
                                                               │ optional
                                                   Home Assistant (lights/media)
```

- **`server.py`** is a dependency‑free Python 3 web server (standard library
  only). It serves the dashboard, stores workouts in SQLite (WAL), runs the
  idle → running → paused → finished workout state machine, and — if configured —
  proxies the allow‑listed Home Assistant actions. The HA token is read from a
  local env file and is **never** sent to the browser or written to logs.
- **The dashboard (`index.html`)** is a single self‑contained page (no build
  step, no framework) that polls the server and renders the track, metrics, and
  home‑automation panel. Being one static page is exactly why it's fast and has
  nothing to crash back to.
- **Telemetry** arrives via `POST /api/treadmill/ingest`. *Any* app or device can
  be the reader — see **Feeding telemetry** below. (The specific reader used on
  the original build is hardware‑specific and is **not** included here.)

### Feeding telemetry

Post a JSON reading as often as you like (≈1 Hz is typical):

```
POST /api/treadmill/ingest
Content-Type: application/json

{ "kph": 8.0, "incline": 1.5, "mode": 2 }
```

- `kph` – current belt speed in km/h (the server converts to mph for display)
- `incline` – current incline percentage
- `mode` – optional integer status flag from your reader (0 if unused)

The server integrates distance and elapsed time, records a delta‑compressed
telemetry track, and drives the workout state machine. When the belt stops, the
run pauses and then finalizes to a saveable summary. If no reader is posting, the
dashboard simply shows an idle state — the chaser setup and history still work.

## Hardware & software needed

**Required**

- A machine on your LAN to run the server (a Raspberry Pi, NAS, mini‑PC, or any
  always‑on box). **Python 3.10+**, standard library only — no `pip install`.
- A screen to show the dashboard: the treadmill's own browser if it has one, a
  cheap tablet mounted on the console in kiosk mode, or any phone/laptop browser.
- A way to read the treadmill's speed/incline and POST it to `/api/treadmill/ingest`.
  This is the one piece that depends on your treadmill. Options include a
  Bluetooth/FTMS bridge, a USB/serial reader, or any smart‑treadmill API — as
  long as it can POST the small JSON payload above.

**Optional**

- **Home Assistant** on the same network, with a long‑lived access token, if you
  want the lights/media/D‑pad panel. Without it, that panel is simply inert.

## Setup

```bash
git clone <your-fork-url> treadmill-chaser
cd treadmill-chaser

# 1. (optional) configure — the app runs in demo mode without this
cp config.example.json config.json       # edit ports / entities / apps
cp .env.example .env                      # only if using Home Assistant

# 2. run
python3 server.py
```

Open `http://<server-ip>:8099/` in a browser. That's it.

> For the complete walkthrough — reaching the console's developer screen,
> choosing a telemetry reader, kiosk setup, and the race — see
> **[INSTALL.md](INSTALL.md)**.

- **Demo mode (no config):** telemetry + the chaser race work immediately. Home
  Assistant stays disabled until you configure it. To populate some example runs
  so the history/past‑run chasers have data, run `python3 seed_workouts.py` while
  the server is up.
- **Home Assistant:** set `home_assistant.enabled` to `true` in `config.json`,
  fill in your entity IDs and the names of three scripts (`movie_time`,
  `all_off`, `open_app`), and put your long‑lived token in `.env`. Only the
  entities/scripts you name are reachable.
- **Kiosk display:** point any always‑on browser at the dashboard URL and set it
  to stay awake. Any Android kiosk launcher or a browser in fullscreen works.

### Configuration reference

All settings live in `config.json` (copy from `config.example.json`):

| Key | Meaning |
| --- | --- |
| `port` | Port the dashboard/server listens on (default `8099`). |
| `logs_dir` | Optional directory for human‑readable per‑run JSON logs. Empty = off. |
| `home_assistant.enabled` | Master switch for the HA proxy. |
| `home_assistant.base_url` | Your Home Assistant URL (e.g. `http://127.0.0.1:8123`). |
| `home_assistant.token_env_file` | Path to the env file holding `HA_TOKEN=`. |
| `home_assistant.entities` | The lamp / Apple TV / remote / TV entity IDs. |
| `home_assistant.scripts` | Script entity IDs for Movie Time, All Off, Open App. |
| `home_assistant.apps` | Button label → the "source" string your Open‑App script selects. |

Secrets (`.env`) and your real `config.json` are git‑ignored.

## Project layout

```
server.py             # the whole backend (stdlib only)
index.html            # the whole frontend (no build step)
seed_workouts.py      # optional: post synthetic runs for a populated demo
config.example.json   # copy to config.json and edit
.env.example          # copy to .env (only for Home Assistant)
assets/avatars/       # runner avatar art
icons/                # app-launcher logos
logo.svg              # placeholder brand mark — swap for your own
```

## License

The MIT license (see [LICENSE](LICENSE)) covers the **source code** of this
project only.

### Third‑party trademarks

**NordicTrack** and **iFit** are trademarks of their respective owners (ICON
Health & Fitness, Inc.). This is an independent, unofficial project and is **not**
affiliated with, authorized, sponsored, or endorsed by NordicTrack, iFit, or
ICON. It does **not** modify, redistribute, or circumvent their software — it
simply runs its own dashboard alongside a treadmill and reads live telemetry.
Those names appear here only to describe what the project was originally built
for.

The streaming‑service logos under `icons/` (Netflix, Disney+, HBO Max, and
others) are the trademarks and copyrighted artwork of their respective owners.
They are included **only** as recognizable buttons for the optional app‑launcher
panel and are **not** covered by the MIT license above. Their inclusion does not
imply any affiliation with, sponsorship by, or endorsement from those companies.

If you own one of these marks and would like it removed, please open an issue or
contact us and we will take it down promptly. If you'd rather not ship them at
all, you can delete the files in `icons/` (or the whole app‑launcher panel) with
no effect on the treadmill or racing features.

---

**Built by Directive LLC** · <!-- https://your-directive-site.example --> _(site link coming soon)_
