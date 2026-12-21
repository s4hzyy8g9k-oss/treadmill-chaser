# Installing Treadmill Chaser — the full how‑to

This is the complete, start‑to‑finish guide for putting Treadmill Chaser on a
treadmill like the one it was built for: an older **NordicTrack** whose stock
**iFit** console had slowed down and kept crashing between runs. If you just want
the software, jump to **[Step 3](#step-3--deploy-treadmill-chaser)** — but the
first two steps are the part most people get stuck on, so they're covered in full.

The journey has four stages:

1. **[Get to the console's developer screen](#step-1--reach-the-consoles-developer-screen)** — so it can show your own web page instead of only iFit.
2. **[Read the treadmill's telemetry](#step-2--read-the-treadmills-telemetry)** — speed and incline, posted to Treadmill Chaser.
3. **[Deploy Treadmill Chaser](#step-3--deploy-treadmill-chaser)** — the local server and dashboard.
4. **[(Optional) Wire in your smart home](#step-4-optional--wire-in-home-assistant)** — lights and media from the belt.

> **Read this first — safety and scope.** Treadmill Chaser is a **display, race,
> and run recorder**. It does **not** start, stop, or change the speed of the
> belt — the treadmill is always driven by its own physical controls. Nothing
> here modifies, redistributes, or circumvents NordicTrack's or iFit's software;
> you're putting your *own* web page in front of the console and reading telemetry
> the machine already broadcasts. You do all of this **at your own risk**, and you
> are responsible for anything you change on your own hardware. If your treadmill
> is under warranty or on an active iFit subscription you still want, weigh that
> before you start.

---

## What you'll need

**Hardware**

- The treadmill, and a few minutes of patience with its console.
- An always‑on machine on your home network to run the server — a Raspberry Pi,
  a NAS, a mini‑PC, or any spare box. It needs **Python 3.10+** (standard library
  only — there is nothing to `pip install`).
- A screen for the dashboard: the console's own browser if it can reach a URL, or
  a cheap tablet mounted on the console in kiosk mode. Any phone or laptop browser
  works for testing.

**Software / accounts**

- A **telemetry reader** that can read your treadmill's live speed and incline and
  POST it to the server (Step 2). This is the one piece that depends on your
  specific machine.
- **(Optional)** Home Assistant on the same network, if you want the lights/media
  panel.

---

## Step 1 — Reach the console's developer screen

The stock console only ever shows iFit. To make it display your own page, you
first need to reach the console's hidden **developer / privileged screen**, which
on these NordicTrack consoles is gated behind a **response code** you generate.

I didn't work this out myself — I learned the whole process, including how to
generate the code, from **[@gearsandtech](https://www.youtube.com/@gearsandtech)**.
His walkthrough is the clearest one out there and he'd rather send people to the
video than straight to the generator, so start there:

```
https://youtu.be/STST9iP-g64
```

Follow his video for the exact tap sequence and the response‑code step for your
console model — the specifics vary by hardware revision, and the video keeps up to
date in a way a copied‑down sequence here would not. In broad strokes it is:

1. Open the hidden maintenance/developer menu on the console (tap sequence in the video).
2. Generate and enter the **response code** that unlocks the privileged screen (shown in the video).
3. From the privileged screen, point the console's browser at your dashboard URL
   (you'll have that after Step 3), or install a kiosk browser that does.

> **Credit where it's due:** huge thanks to **@gearsandtech** — this step simply
> would not be approachable without that video. Go watch it, and consider
> subscribing.

---

## Step 2 — Read the treadmill's telemetry

Treadmill Chaser shows live speed, distance, pace, incline and elevation — and
drives the race — from a tiny JSON reading your treadmill reports. **Anything**
that can read your belt's speed/incline and make an HTTP POST can be the reader;
the app doesn't care how you get the numbers, only that they arrive.

The contract is one endpoint:

```
POST /api/treadmill/ingest
Content-Type: application/json

{ "kph": 8.0, "incline": 1.5, "mode": 2 }
```

- `kph` — current belt speed in km/h (the app converts to mph for display)
- `incline` — current incline percentage
- `mode` — optional status flag from your reader (use `0` if you don't have one)

Post a reading about once a second while you run. The server integrates distance
and elapsed time, records the pace track, and runs the idle → running → paused →
finished state machine on its own. When the belt stops, the run finalizes into a
saveable summary. If nothing is posting, the dashboard just shows an idle state —
the chaser setup and history still work.

**The reader I used.** My console is a NordicTrack with an ICON **"FitPro"**
control board, so the telemetry uses **no Bluetooth and no paid app** — it comes
straight off the board. The reader is **FitPro Read**, a small companion app that
runs *on the console tablet itself*: it claims the console's internal **USB link**
to the treadmill's control board (the ICON "FitPro" HID protocol these consoles
speak), reads live speed and incline directly, and POSTs them to
`/api/treadmill/ingest`. **It's included in this repo under [`reader/`](reader/)** —
build and run notes are in that folder. It's based on the open‑source FitPro
protocol work that decodes this USB link on ICON/NordicTrack machines (strideApp,
qdomyos‑zwift's `android-debug-fitpro-treadmill.apk`, Hyperborea). It's free and
fully local — nothing leaves your LAN.

> This USB route is specific to ICON **"FitPro"** consoles and needs the console's
> privileged/developer access with iFit disabled (Step 1). On any other treadmill,
> use one of the generic readers below instead.

You don't have to go the FitPro‑USB route. Other ways people feed the endpoint:

- A **Bluetooth/FTMS bridge** (many modern treadmills broadcast the standard
  Fitness Machine Service; a small script can relay it).
- A **USB/serial reader** tapping the console's data line.
- Any **smart‑treadmill API** or existing integration that can be made to POST the
  JSON above.

As long as it POSTs `{ "kph", "incline", "mode" }`, Treadmill Chaser is happy.

---

## Step 3 — Deploy Treadmill Chaser

The app is a single dependency‑free Python server plus one static HTML page. No
build step, no framework, no database to install (it uses SQLite, which ships with
Python).

```bash
git clone <your-fork-url> treadmill-chaser
cd treadmill-chaser

# 1. (optional) configure — the app runs in demo mode without this
cp config.example.json config.json       # edit port / entities / apps
cp .env.example .env                      # only if using Home Assistant

# 2. run
python3 server.py
```

Then open **`http://<server-ip>:8099/`** in any browser. That's the dashboard.

![The Treadmill Chaser dashboard](docs/img/dashboard.png)

- **Demo mode (no config):** the dashboard and the chaser race work immediately,
  so you can try everything before any treadmill is wired up. To populate some
  example runs so the history and past‑run chasers have data, run
  `python3 seed_workouts.py` while the server is up.
- **Autostart:** on a Pi/NAS, run `server.py` under `systemd`, `pm2`, or a simple
  `@reboot` cron entry so it comes back after a power cut. (It's one process with
  no dependencies, so any supervisor works.)

### Point the console at it

Back on the console's developer screen from Step 1, set its browser (or a kiosk
launcher) to open `http://<server-ip>:8099/` and stay awake/fullscreen. On my
build I use **Fully Kiosk Browser** for this — its paid *Plus* license (a
one‑time ~$11.65 per‑device fee) is the one thing I bought for the project, and it's what
locks the dashboard to a single, always‑on fullscreen page on the console. Any
Android kiosk launcher works, though, and so does a browser pinned in fullscreen.
Because it's one lightweight local page, it loads instantly and has nothing to
crash back to.

### Set up the race

This is the fun part. Tap the runner chip to pick who's running — everyone gets a
profile and an avatar:

![Pick your runner](docs/img/avatars.png)

Then open the chasers panel. A **chaser** can be a **pacer** at any constant speed…

![Set a pacer](docs/img/pacer.png)

…or one of your **own past runs**, which replays at the exact pace you actually
held, so you're racing your old self:

![Race your past runs](docs/img/past-runs.png)

Start the run, and they race you around the oval in real time — pull ahead, or get
chased down:

![The live race](docs/img/race.png)

Every session is saved to a local SQLite database with splits, a pace sparkline,
automatic split classification, and per‑user personal‑record detection (1K, 1 mile,
5K, 8K, 10K).

### Configuration reference

All settings live in `config.json` (copied from `config.example.json`):

| Key | Meaning |
| --- | --- |
| `port` | Port the dashboard/server listens on (default `8099`). |
| `logs_dir` | Optional directory for human‑readable per‑run JSON logs. Empty = off. |
| `home_assistant.enabled` | Master switch for the Home Assistant panel (Step 4). |
| `home_assistant.base_url` | Your Home Assistant URL (e.g. `http://127.0.0.1:8123`). |
| `home_assistant.token_env_file` | Path to the env file holding `HA_TOKEN=`. |
| `home_assistant.entities` | The lamp / Apple TV / remote / TV entity IDs. |
| `home_assistant.scripts` | Script entity IDs for Movie Time, All Off, Open App. |
| `home_assistant.apps` | Button label → the "source" string your Open‑App script selects. |

Your real `config.json` and `.env` are git‑ignored, so your entity names and
tokens never get committed.

---

## Step 4 (optional) — Wire in Home Assistant

If you run **Home Assistant** on the same network, you can add the lights/media
panel and the Apple‑TV‑style D‑pad you can see on the dashboard above — so you can
dim the room, start "movie time," or drive the TV without stepping off the belt.

1. In `config.json`, set `home_assistant.enabled` to `true`.
2. Fill in your real entity IDs under `entities`, and the names of three scripts
   (`movie_time`, `all_off`, `open_app`) under `scripts`.
3. Create a **long‑lived access token** in Home Assistant (your profile → Security)
   and put it in `.env` as `HA_TOKEN=...`.

Only the entities and scripts you name are reachable through the proxy — nothing
else in your home is exposed. The token is read server‑side only and is **never**
sent to the browser or written to logs. Without Home Assistant, the panel is
simply inert and the rest of the app is unaffected.

---

## Troubleshooting

- **Dashboard loads but shows an idle state.** Nothing is posting telemetry yet —
  that's Step 2. The race setup and history still work without it.
- **Race never moves.** The reader needs to post `kph` greater than `0` while you
  run; check that it's actually reaching `POST /api/treadmill/ingest` (watch the
  server's console output).
- **Home Assistant buttons do nothing.** Confirm `home_assistant.enabled` is
  `true`, the token in `.env` is valid, and the entity/script IDs match exactly.
- **Console won't hold the page.** Use a dedicated kiosk launcher set to keep the
  screen awake; some stock browsers sleep or reload on their own.

---

## Credits & acknowledgements

- **[@gearsandtech](https://www.youtube.com/@gearsandtech)** — for the developer‑screen
  walkthrough and for showing how to generate the response code. This project's
  Step 1 rests entirely on that video: <https://youtu.be/STST9iP-g64>. Thank you.
- **[TELEMETRY APP — name]** — the telemetry reader used on the original build. _(credited in full once confirmed.)_

**NordicTrack** and **iFit** are trademarks of their respective owners (ICON
Health & Fitness, Inc.). This is an independent, unofficial project and is **not**
affiliated with, authorized, sponsored, or endorsed by NordicTrack, iFit, or ICON.
See the [README](README.md#third-party-trademarks) for the full trademark notice.

---

**Built by Directive LLC.**
