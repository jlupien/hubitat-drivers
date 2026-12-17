# Superior Plus Propane (Hubitat driver)

Reads tank level from the Superior Plus Propane US customer portal
(mysuperioraccountlogin.com) into Hubitat device attributes, twice a
day, so an event logger or dashboard can build the level history the portal
itself does not keep. Namespace `jlupien`, single virtual device, no
child devices.

Portal flow and HTML shapes are ported from the Home Assistant
integration
[connorgallopo/Superior-Plus-Propane-US-and-CA](https://github.com/connorgallopo/Superior-Plus-Propane-US-and-CA)
(MIT, © 2025 Connor Gallopo), `api_us.py` / `api.py` at commit
`2ad5211` (2026.12.0). The US portal has no JSON API: it is an ASP.NET
form login (antiforgery token + cookies) followed by an HTML scrape of
the `/Tank` page. A fresh login is done on every poll.

## Install

1. Hubitat → **Drivers Code** → **New Driver** → paste
   `drivers/superior-plus-propane.groovy` → **Save**.
2. **Devices** → **Add Device** → **Virtual** → type
   **Superior Plus Propane** (namespace `jlupien`), name it e.g.
   "Propane Tanks", assign a room.
3. Open the device, enter the portal email and password in
   **Preferences**, **Save Preferences**. Saving triggers a poll a few
   seconds later; check the device page attributes and the hub log.
4. To get history: add the device to a Maker API instance feeding an
   event logger. Every successful poll force-sends events for the key
   attributes even when unchanged, so a logger records two points
   per day.

## Preferences

| Preference | Meaning |
|---|---|
| Portal email address | Superior portal login email |
| Portal password | Superior portal password (stored by Hubitat, sent only to the portal over HTTPS, never logged) |
| Tank match | Optional substring of the tank ID/address to pick one tank when the account has several entries; blank = first entry |
| Stale threshold days | Warn in the log when the tank reading is older than this (default 3) |
| Debug logging | Verbose per-request logging (stages, HTTP statuses, cookie counts; never credentials, cookies, or bodies) |

## Attributes

| Attribute | Type | Notes |
|---|---|---|
| `level` | number | Percent full |
| `gallons` | number | Approx. gallons in tank, as the portal states it |
| `capacity` | number | Tank capacity in gallons (360 for the combined 3×120 entry) |
| `readingDate` | string | `M/D/YYYY`; the portal gives no time of day |
| `readingAgeDays` | number | Whole days between `readingDate` and today (hub local) |
| `pricePerGallon` | number | Current price from the tank row |
| `deliveryStatus` | string | Tracker label: `No Order Yet`, `Scheduling Delivery`, `Delivery Scheduled`, or `Delivered` |
| `lastDeliveryDate` | string | `M/D/YYYY` |
| `scheduledDeliveryDate` | string | `M/D/YYYY`, or empty when nothing is scheduled |
| `tankId` | string | Slug of the service-address cell (e.g. `123-main-street`); no account numbers are exposed |
| `lastPoll` | string | Last successful poll, hub local time |
| `connectionStatus` | string | `awaiting credentials`, `ok`, `login failed`, or `portal error` |
| `lastError` | string | Last failure message (sanitized), empty after a good poll |

## Polling and failure behavior

- Polls at **6:07 AM and 6:07 PM** hub local time, plus on demand via
  the **Refresh** command and a few seconds after preferences are
  saved. Twice daily means a once-a-day tank-monitor report is picked
  up within ~12 hours and one failed poll does not lose a whole day.
- Each poll: GET login page → harvest antiforgery token/cookie → POST
  credentials → visit `/` and `/Customers` (the tank page stays empty
  until the session has visited them) → GET `/Tank` → parse.
- Communication/portal failures retry once after 5 seconds with a fresh
  login; rejected credentials do not retry. On any failure,
  `connectionStatus`/`lastError` say what happened and the last good
  attribute values are kept.
- **Stale readings:** if `readingAgeDays` exceeds the stale threshold,
  every poll logs a warning. The attribute is the signal for rules or
  notifications; the driver sends no notifications itself. A reading
  date that stops advancing is how a dead tank radio shows up.
- Requests carry browser-like headers (desktop Chrome user agent etc.)
  because the portal sits behind bot filtering, per the HA integration.
  30-second timeout per request.

## Testing

`tests/parser_test.py` replicates the driver's parsing regexes in
Python (no Groovy runtime on the dev machine) and checks them against
the HA integration's test-fixture HTML shapes, a row shaped like Jeff's
live account (360 gal, 59%, ~212 gal, $4.0515, "No Order Yet"), a
scheduled-delivery tracker, token extraction in both attribute orders,
and cookie-header splitting. All checks pass as of 2026-12-17. It
validates parsing logic only; the first live poll settles cookie
handling through Hubitat's HTTP client and the real page markup.

## Known unknowns for the first live poll

- Whether Hubitat's sync HTTP client returns multiple `Set-Cookie`
  headers as a list or comma-joins them (the driver handles both, plus
  manual redirect following if the client does not follow them).
- Whether the real tank row's capacity text matches `NNN gal.` and the
  first `$` amount in the row is the price (both as the HA integration
  assumes; verified values Dec 17: 360 gal, $4.0515).
- Whether the portal's bot filtering accepts the hub's requests with
  the browser-like headers (it accepts the HA integration's).
