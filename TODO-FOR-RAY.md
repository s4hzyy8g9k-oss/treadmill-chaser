# Before you publish — Ray's checklist

> ⚠️ **Delete this file before you push the repo public** — it's a private note to
> you and is the only place your name appears. Everything else is already scrubbed.

This folder is a **prepared, scrubbed public copy**. Your private working setup in
`treadmill-remote/` was left completely untouched. Everything below is yours to do.

## Must do before the repo goes public

1. **Create the GitHub organization + repo.**
   - Make the `Directive LLC` org (or your chosen name) on GitHub.
   - Create an empty repo (suggested name: `treadmill-chaser`).
   - From inside this folder:
     ```bash
     git remote add origin git@github.com:<org>/treadmill-chaser.git
     git push -u origin main      # this folder is already a local git repo with one commit
     ```
     (Local history was committed for you; nothing is pushed until you run this.)

2. **Record the demo video** and drop the link into the README.
   - Placeholder is at the very top of `README.md` (search for `Demo video`).
   - There's also a site‑link placeholder in the footer: `https://your-directive-site.example`.

3. **Final review / read‑through.** Skim `server.py`, `index.html`, and
   `config.example.json` once more with fresh eyes. In particular confirm you're
   comfortable with everything in the "Decisions I made for you" list below.

## Please review — judgment calls I couldn't make for you

4. **Third‑party art / trademarks.** _Mostly handled — one thing left to confirm._
   - **Done:** removed the `flash` avatar (comic‑character likeness) and the
     car‑brand avatars (`audi_s5`, `mercedes_gle`, `sports_car`). 13 generic
     animal/figure avatars remain (cat, dragonfly, greyhound, ostrich, bee,
     falcon, turtle, stallion, running figures, bodybuilder, winged shoe).
   - **Done:** the `icons/` streaming logos (Netflix, Disney+, HBO Max, …) are
     kept, with a **trademark disclaimer + remove‑on‑request note** added to the
     README (under "License → Third‑party trademarks"), and the MIT grant is now
     scoped to the source code only. This mirrors how icon‑library repos handle it.
   - **Your call left:** if you'd rather not ship the streaming logos at all under
     the Directive name, delete the files in `icons/` (or drop the app‑launcher
     panel) — no effect on the treadmill or racing features. Otherwise nothing to do.

5. **Demo database.** No database ships (it's git‑ignored and regenerates on
   first run). If you want visitors to see a populated history immediately,
   either leave `seed_workouts.py` for them to run, or commit a small prebuilt
   `treadmill_runs.db` (remove it from `.gitignore` first). Your call.

6. **Logo.** `logo.svg` is a neutral placeholder (a runner on a track ring).
   Swap in a real Directive mark whenever you have one — it's referenced as the
   header icon and the workout‑summary logo.

## What I already did (so you don't have to re‑check)

- **Separate folder.** This is a brand‑new `treadmill-chaser/` folder. The live
  `treadmill-remote/` setup was not modified in any way.
- **On‑screen start button removed.** All belt‑actuation code (the still‑in‑debug
  start/stop/speed/incline control, the one‑shot command model, the temporary
  control‑endpoint diagnostic logging) was removed from both the server and the
  dashboard. The run/pause/finish/save flow still works — it's driven by the
  physical belt via telemetry. Verified the app boots, serves, ingests telemetry,
  races, and saves runs without it; the old `/api/treadmill/control` route now
  returns 404.
- **Scrubbed.** No API keys/tokens, no home or tablet IP addresses, no hostnames,
  no device/entity IDs, no package names, no Wi‑Fi details, and no personal names
  (yours or family). Home/device specifics were replaced with placeholders in
  `config.example.json`; the Home Assistant token now loads from a git‑ignored
  `.env` (see `.env.example`). Demo users are generic ("Runner One/Two/Guest").
- **Config split out.** All site‑specific settings live in `config.json` (copy of
  `config.example.json`). `.env` and `config.json` are git‑ignored so you can't
  accidentally commit real values.
- **Device‑specific plumbing dropped.** The tablet/ADB kiosk glue (brightness
  control, vendor‑app relaunch, auto‑return, USB taps) was removed — it was tied
  to one exact tablet/console. Telemetry now comes from any reader via the
  documented `/api/treadmill/ingest` contract (see README).
- **Docs added.** `README.md` (what it does, how it works, hardware/software,
  setup, telemetry contract, config reference, demo‑video placeholder, "Built by
  Directive LLC"), `LICENSE` (MIT, Directive LLC), and this file.

## Optional, later

- Re‑introduce on‑screen belt control once it's out of debug (it was intentionally
  excluded here).
- Add a sample telemetry reader (e.g. a tiny FTMS/Bluetooth bridge) so people can
  get live data without writing their own.
- A short CONTRIBUTING note and a screenshot or two in the README go a long way
  for buzz.
