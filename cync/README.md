# Cync

Hubitat drivers for GE Cync Wi-Fi lights through the **Cync cloud**.
Built for the CYNC Dynamic Effects Neon-Shape Light (Wi-Fi only, no
Matter/Zigbee/Z-Wave), which previously could only be controlled from
Hubitat indirectly through Alexa routines.

## How it works

The parent driver (`Cync`) logs in over HTTPS to `api.gelighting.com`
(email/password, with an emailed two-factor code at first login),
discovers homes and devices, and creates one child device
(`Cync Light`, RGBW) per light. It then holds a persistent TLS socket
to the Cync control server (`cm-sec.gelighting.com:23779`) for
commands and pushed state, with a 20-second ping heartbeat, silence
and status watchdogs, reconnect with backoff, a status query every
30 seconds, and access-token refresh before expiry.

State comes from the device, not from optimism: status pages and
pushed updates (SYNC / PIPE_SYNC) set switch, level, color mode,
color temperature or RGB, and online. Commands update the child
optimistically once the packet is on the socket, then a status query
3 seconds later confirms or corrects it.

**This is cloud control.** These lights have no local radio Hubitat
can talk to, so internet or Cync-cloud outages mean no control and
stale state. The protocol is reverse-engineered (see Credits) and
GE/Savant can break it at any time. The control server also presents
an expired, name-mismatched TLS certificate, so the socket is opened
with certificate verification relaxed (`ignoreSSLIssues`); traffic is
encrypted but the server identity is not verified.

**One connection per account.** The Cync server allows a single
control connection per account. Do not run this driver and Home
Assistant's Cync integration (or a second copy of this driver) on the
same account; they will kick each other off in a reconnect loop. The
Alexa Cync skill uses a different path and coexists fine.

## Read-only by default (important)

`allowControlCommands` in the parent preferences defaults **off**.
With it off, the driver logs in, discovers, probes, pings, and reads
status, but refuses every power/brightness/color/combo packet before
it reaches the socket. Brightness and color commands can turn a
light on, so they are gated exactly like power.

This lets you install, log in, and verify state reporting without
any risk of changing a light. Turn the preference on when you are
ready for Hubitat to actually control the lights.

## Scope

- Lights only: on/off, level, color temperature, RGB, state
  feedback, online. Child DNIs are `jlupien-cync-<homeId>-<meshId>`.
- No light shows, music sync, or segment control. Those stay in the
  Cync app (and Alexa, if the skill stays linked).
- Plugs, switches, and fans are discovered and can route mesh
  commands, but get no child device.
- Color temperature maps Cync's 1-100 scale (1 = most blue/cool,
  100 = most orange/warm) linearly onto 7000K-2000K, the Neon
  strip's rated range. It is an approximation, not a measurement.
- Fade durations (`setLevel`/`setColorTemperature` duration args)
  are accepted and ignored; the protocol has no fade parameter here.
- While the socket is down, the latest command per device is
  queued and replayed on reconnect if it is under 2 minutes old
  (the `allowControlCommands` gate is rechecked at replay). Older
  commands are dropped and logged. Rules that must not miss should
  still check state afterward.
- Level/color commands go through the combo packet (power +
  brightness + color in one), preserving attributes the caller did
  not specify, so they reliably turn the light on. Level 0 in
  `setColor`/`setColorTemperature` means off.
- Child `online` is `online`/`offline` from device reports, or
  `unknown` when the parent cannot currently reach the cloud; the
  switch attribute keeps its last confirmed value in that case.
- Color temperature direction is an open question: this driver
  follows OpenCync's documentation (1 = cool); Home Assistant maps
  the scale the opposite way. Verify against a
  known preset in the Cync app before trusting absolute Kelvin.

## Installation

### Option 1: Hubitat Package Manager (Recommended)

1. Open **Hubitat Package Manager** (HPM)
2. Select **Install** → **From URL**
3. Enter: `https://raw.githubusercontent.com/jlupien/hubitat-drivers/master/cync/packageManifest.json`
4. Click **Next** and follow the prompts to install

Don't have HPM? [Install it first](https://community.hubitat.com/t/how-to-install-hubitat-package-manager-or-any-other-user-app/92387) - it makes managing updates easy.

### Option 2: Manual Installation

1. Drivers Code -> New Driver -> paste `drivers/cync-light.groovy`,
   Save. (Child first, so discovery can create it.)
2. Drivers Code -> New Driver -> paste `drivers/cync.groovy`, Save.

## Setup

1. Devices -> Add Virtual Device -> type **Cync**, name it e.g.
   "Cync".
2. Open the parent device, enter the Cync email and password in
   Preferences, leave `allowControlCommands` **off**, Save.
3. First login usually requires two-factor: `connectionStatus`
   becomes `2fa-required` and a code is emailed. Enter the code in
   the `twoFactorCode` preference and Save. On success the driver
   clears the code from preferences. If no code arrives, run the
   parent's **requestTwoFactorCode** command.
4. Watch `connectionStatus` go `connecting` -> `online` and a child
   device appear per light, named with its Cync app display name.
   Child state (`switch`, `level`, `colorMode`, and
   `colorTemperature` or `hue`/`saturation`/`RGB`) reflects the
   light's real current state, with `lastUpdate` advancing roughly
   every 30 seconds.
5. When ready, turn `allowControlCommands` **on** in the parent
   preferences and Save to enable control.

## Troubleshooting

- `connectionStatus` stuck at `2fa-required`: enter the emailed
  code in `twoFactorCode`, or run **requestTwoFactorCode** for a
  fresh one (codes are valid for 2 hours; resends are rate-limited).
- Repeated DISCONNECTs in the log: another client (Home Assistant,
  a second copy of this driver) is using the same Cync account.
  Only one control connection per account is allowed.
- Commands logged as `BLOCKED`: `allowControlCommands` is off.
- Child state stale: check the parent's `connectionStatus`. A
  single reconnect after a network blip is normal; the driver
  recovers on its own, including after a hub reboot.

## Credits and license

Protocol handling is a Groovy port of
[OpenCync](https://github.com/iacsha/opencync) 0.8.0 (GPL-3.0), the
maintained continuation of pycync by Kinachi249, which powers Home
Assistant's core Cync integration. Packet layouts, command codes,
status parsing, auth flow, and watchdog timings follow that library.
This package is therefore GPL-3.0; see `LICENSE` in this folder
(the rest of this repository is Apache-2.0).
