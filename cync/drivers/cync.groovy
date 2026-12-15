/**
 *  Cync Parent Driver for Hubitat
 *
 *  Copyright (C) 2026 Jeff Lupien
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 *  Controls GE Cync Wi-Fi lights through the Cync cloud. The parent logs
 *  in over HTTPS (api.gelighting.com, with emailed two-factor codes),
 *  discovers homes/devices, creates one child RGBW device per light, and
 *  holds a persistent TLS socket to the Cync control server
 *  (cm-sec.gelighting.com:23779) for commands and pushed state. There is
 *  no local control path: these devices are Wi-Fi cloud devices with no
 *  Matter/Zigbee/Z-Wave radio, so if the Cync cloud or the internet
 *  connection is down, Hubitat cannot reach them.
 *
 *  The wire protocol is reverse-engineered, not documented by GE. This
 *  driver is a Groovy port of the protocol handling in OpenCync
 *  (https://github.com/iacsha/opencync, GPL-3.0), itself a maintained
 *  continuation of pycync by Kinachi249, the library behind Home
 *  Assistant's core Cync integration. Packet layouts, command codes,
 *  status-page parsing, heartbeat/watchdog timings, and the auth flow
 *  below follow OpenCync 0.8.0. GE/Savant can change or break this
 *  protocol at any time.
 *
 *  Design notes:
 *  - Only one cloud connection per Cync account is allowed by the
 *    server. Running this driver and Home Assistant's Cync integration
 *    (or another copy of this driver) on the same account makes the
 *    two clients kick each other off in a reconnect loop. The Alexa
 *    Cync skill uses a different path and coexists fine.
 *  - The control server presents an expired certificate with a
 *    mismatched name (OpenCync notes it is 2+ years expired), so the
 *    socket is opened with ignoreSSLIssues. Traffic is still TLS
 *    encrypted, but the server identity is not verified. The login
 *    packet carries the account "authorize" string over that socket.
 *  - Hubitat's rawSocket interface is documented as alpha. The driver
 *    therefore treats the socket as unreliable: 20 s ping heartbeat,
 *    70 s silence watchdog, 150 s unanswered-status-query watchdog,
 *    and reconnect with backoff (10 s doubling to a 5 min cap, reset
 *    on a successful login acknowledgement).
 *  - Drivers have no atomicState (that is app-only and silently fails
 *    to persist in drivers). All cross-execution state lives in state,
 *    and nested-map mutations are always followed by reassigning the
 *    top-level state key so Hubitat persists them.
 *  - Credentials are entered by the user in this device's preferences
 *    and are never logged. Tokens and the authorize string are kept in
 *    state (needed across executions) and are never logged either; the
 *    login packet hex is never logged for the same reason.
 *  - Control commands are gated behind the allowControlCommands
 *    preference, which defaults OFF. With it off, the driver is
 *    read-only: login, discovery, probe, ping, and status queries
 *    still run, but power/brightness/color/combo packets are refused
 *    before they reach the socket, so installation and state
 *    verification cannot change a light. Brightness and color
 *    commands can turn a light on, so they are gated exactly like
 *    power.
 *  - v1 scope: lights only (on/off, level, color temperature, RGB,
 *    state feedback). No light shows, music sync, or segment control;
 *    those stay in the Cync app. Plugs/switches/fans are discovered
 *    and can act as mesh hubs for routing, but get no child device.
 *
 *  Change history:
 *    2026-12-14  Jeff Lupien  1.0.0  Initial release - HTTPS login with
 *                                     email 2FA, token refresh, home/
 *                                     device discovery, child RGBW
 *                                     creation, TLS socket with login/
 *                                     probe/ping/status, pushed state
 *                                     (SYNC, PIPE_SYNC, status pages),
 *                                     power/brightness/color-temp/RGB/
 *                                     combo commands behind an opt-in
 *                                     allowControlCommands gate that
 *                                     defaults off (read-only).
 *    2026-12-14  Jeff Lupien  1.0.1  Fix rawSocket.connect argument order
 *                                     (options map first); the documented
 *                                     (host, port, options) order throws
 *                                     No signature of method on the hub.
 *                                     Login + discovery verified live;
 *                                     socket never opened in 1.0.0.
 *    2026-12-14  Jeff Lupien  1.0.2  Code-review fixes: reconnect when
 *                                     the socket drops between connect
 *                                     and login ack; resend login if
 *                                     the fallback fired before the
 *                                     socket opened; singleThreaded;
 *                                     socketStatus logged at info;
 *                                     64 KB socket buffer.
 *    2026-12-14  Jeff Lupien  1.1.0  Code-review fixes (see
 *                                     CODE-REVIEW-2026-12-14.md):
 *                                     initialize/reboot socket reset
 *                                     and heartbeat self-heal;
 *                                     partial discovery no longer
 *                                     wipes devices; per-device
 *                                     discovery isolation; dead
 *                                     refresh-token / stale-authorize
 *                                     recovery to REST re-login;
 *                                     credential-change cleanup;
 *                                     DISCONNECT backoff escalation;
 *                                     reconnect-timer idempotence;
 *                                     wifiConnected reset on login
 *                                     ack, status query to all hubs;
 *                                     child availability propagation;
 *                                     command queue while offline
 *                                     (latest per device, 2 min);
 *                                     CAN_ACT_AS_WIFI_PROXY hub
 *                                     selection; auth robustness
 *                                     (2FA only on HTTP 400, login
 *                                     field validation, error
 *                                     messages logged). Kelvin
 *                                     mapping unchanged pending
 *                                     live verification (B1).
 */

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.Field
import java.security.MessageDigest

@Field static final String VERSION = "1.1.0"
@Field static final String REST_BASE = "https://api.gelighting.com"
@Field static final String GE_CORP_ID = "1007d2ad150c4000"
@Field static final String TCP_HOST = "cm-sec.gelighting.com"
@Field static final Integer TCP_PORT = 23779
@Field static final Integer HTTP_TIMEOUT = 30

// Cync REST error codes (OpenCync const.py).
@Field static final Integer ERR_INVALID_PASSWORD = 4001007
@Field static final Integer ERR_INVALID_TWO_FACTOR = 4001379
@Field static final Integer ERR_USER_NOT_FOUND = 4041011

// Outer packet message types (OpenCync tcp/packet.py MessageType).
@Field static final Integer MSG_LOGIN = 1
@Field static final Integer MSG_HANDSHAKE = 2
@Field static final Integer MSG_SYNC = 4
@Field static final Integer MSG_PIPE = 7
@Field static final Integer MSG_PIPE_SYNC = 8
@Field static final Integer MSG_PROBE = 10
@Field static final Integer MSG_PING = 13
@Field static final Integer MSG_DISCONNECT = 14

// Inner pipe command codes (OpenCync PipeCommandCode).
@Field static final Integer CMD_SET_POWER = 0xd0
@Field static final Integer CMD_SET_BRIGHTNESS = 0xd2
@Field static final Integer CMD_SET_COLOR = 0xe2
@Field static final Integer CMD_DEVICE_STATUS = 0xdb
@Field static final Integer CMD_COMBO = 0xf0
@Field static final Integer CMD_QUERY_STATUS_PAGES = 0x52

@Field static final Integer PROTOCOL_VERSION = 3
@Field static final Integer PIPE_DIRECTION_REQUEST = 0xf8
@Field static final String PING_PACKET_HEX = "d300000000"
@Field static final String GOODBYE_PACKET_HEX = "e30000000103"

// Heartbeat / watchdog timings, from OpenCync tcp_manager.py.
@Field static final Integer HEARTBEAT_SECONDS = 20
@Field static final Long SILENCE_TIMEOUT_MS = 70000L
@Field static final Long LOGIN_ACK_TIMEOUT_MS = 30000L
@Field static final Long STATUS_REPLY_TIMEOUT_MS = 150000L
@Field static final Integer STATUS_POLL_SECONDS = 30
@Field static final Integer RECONNECT_BASE_SECONDS = 10
@Field static final Integer RECONNECT_MAX_SECONDS = 300
// Refresh the access token when it has less than this long left
// (OpenCync refreshes inside a 1-hour window before expiry).
@Field static final Long TOKEN_REFRESH_WINDOW_MS = 3600000L
// Do not re-email a 2FA code more often than this on automatic login
// attempts; the requestTwoFactorCode command forces a resend.
@Field static final Long TWO_FACTOR_RESEND_GUARD_MS = 300000L
// Cap on the hex receive buffer; a status page is a few hundred bytes,
// so anything near this means the stream is desynchronized.
@Field static final Integer RX_BUFFER_MAX_HEX = 32768

// Device type IDs that are lights (OpenCync devices/device_types.py,
// light classes only). 166/167 are the Dynamic Effects Neon strips.
// Note OpenCync's is_light() omits OUTDOOR_NEON_LIGHT_STRIP (73/74);
// they are included here since they speak the same light protocol.
@Field static final Set<Integer> LIGHT_TYPE_IDS = [
    6, 9, 10, 11, 13, 14, 15, 17, 18, 19, 20, 21, 22, 24, 25, 26, 27, 28,
    29, 30, 31, 32, 33, 82, 83, 97, 98, 99, 100, 101, 102, 103, 104, 105,
    107, 108, 109, 128, 129, 130, 131, 132, 134, 135, 136, 137, 138, 140,
    146, 147, 148, 149, 150, 151, 152, 153, 154, 155, 156, 157, 160, 171,
    173, 182,                                   // LIGHT
    8, 23, 34, 35, 71, 72, 110, 123, 133, 139, 158,  // INDOOR_LIGHT_STRIP
    141, 159,                                   // OUTDOOR_LIGHT_STRIP
    166, 167,                                   // NEON_LIGHT_STRIP
    73, 74,                                     // OUTDOOR_NEON_LIGHT_STRIP
    75, 76,                                     // CAFE_STRING_LIGHTS
    46, 47, 142, 143, 144, 145, 161, 162, 163, 164, 165, 169, 170, 174,
    175, 177, 180, 181,                         // DOWNLIGHT
    41, 42, 43, 44,                             // UNDERCABINET_FIXTURES
    168                                         // LIGHT_TILE
] as Set

// Device type IDs with CAN_ACT_AS_WIFI_PROXY (extracted from
// OpenCync devices/capabilities.py 2026-12-14). Only these can act
// as the Wi-Fi hub a packet is addressed to; includes 166/167 Neon.
@Field static final Set<Integer> WIFI_PROXY_TYPE_IDS = [
    36, 37, 38, 39, 40, 41, 42, 43, 44, 46, 47, 48, 49, 51, 52, 53, 55,
    56, 57, 58, 59, 61, 62, 63, 64, 65, 66, 67, 68, 69, 71, 72, 73, 74,
    75, 76, 80, 81, 97, 98, 99, 100, 101, 102, 103, 104, 105, 107, 108,
    109, 110, 111, 116, 117, 118, 119, 120, 121, 123, 124, 125, 128,
    129, 130, 131, 132, 133, 134, 135, 136, 137, 138, 139, 140, 141,
    142, 143, 144, 145, 146, 147, 148, 149, 150, 151, 152, 153, 154,
    155, 156, 157, 158, 159, 160, 161, 162, 163, 164, 165, 166, 167,
    168, 169, 170, 171, 172, 173, 174, 175, 177, 180, 181, 182
] as Set

// Device type IDs with NO_MESH (OpenCync capabilities.py): a SYNC
// packet from one of these cannot carry mesh state.
@Field static final Set<Integer> NO_MESH_TYPE_IDS = [122, 224, 240, 241, 242] as Set

// How long a queued offline command stays replayable, and how long
// the socket must stay up before reconnect backoff resets.
@Field static final Long QUEUED_COMMAND_MAX_AGE_MS = 120000L
@Field static final Long STABLE_UPTIME_RESET_MS = 120000L
@Field static final Long CONNECTING_TIMEOUT_MS = 30000L

metadata {
    definition(
        name: "Cync",
        namespace: "jlupien",
        author: "Jeff Lupien",
        importUrl: "https://raw.githubusercontent.com/jlupien/hubitat-drivers/master/cync/drivers/cync.groovy",
        singleThreaded: true
    ) {
        capability "Initialize"  // initialize()
        capability "Refresh"     // refresh()

        // offline, connecting, online, 2fa-required, error
        attribute "connectionStatus", "string"
        attribute "lastDiscovery", "string"
        attribute "deviceCount", "number"

        command "discoverDevices"
        command "requestTwoFactorCode"
        command "reconnect"
    }

    preferences {
        input name: "userName", type: "text", title: "Cync email", required: true
        input name: "password", type: "password", title: "Cync password", required: true
        input name: "twoFactorCode", type: "password", title: "Two-factor code (emailed at first login; leave blank until asked)", required: false
        input name: "allowControlCommands", type: "bool", title: "Allow control commands (power / brightness / color)",
            defaultValue: false,
            description: "OFF (default) = read-only: login, discovery, and status only; no command that can change or turn on a light is sent. Turn this on only when you are ready for Hubitat to actually control the lights."
        input name: "enableDebugLogging", type: "bool", title: "Enable Debug Logging", defaultValue: false
        input name: "enableInfoLogging", type: "bool", title: "Enable Description Text (Info) Logging", defaultValue: true
        input name: "enableWarnLogging", type: "bool", title: "Enable Warning Logging", defaultValue: true
        input name: "enableErrorLogging", type: "bool", title: "Enable Error Logging", defaultValue: true
    }
}

// ========== Lifecycle ==========

def installed() {
    infoLog("installed: Cync ${VERSION} installed")
    initialize()
}

def initialize() {
    debugLog("initialize: starting")
    unschedule()
    // B3: after a hub reboot (or a manual Initialize) every socket
    // state flag in state is stale: the rawSocket is gone but
    // loginAcked/socketConnecting/loginSentAt may still claim
    // otherwise, which used to strand the driver forever because
    // ensureSession() saw "already connecting/logged in". Reset all
    // of it and close whatever socket the hub thinks exists.
    closeSocket()
    resetSocketState()
    state.reconnectPending = false
    state.nextReconnectAt = null
    state.intentionalClose = false
    if (!settings.userName || !settings.password) {
        warnLog("initialize: Cync email/password not set - enter them in Preferences and save")
        clearTokens()
        setConnectionStatus("offline")
        propagateChildAvailability("unknown")
        return
    }
    startLoops()
    ensureSession()
    debugLog("initialize: complete")
}

private def resetSocketState() {
    state.loginAcked = false
    state.socketConnecting = false
    state.socketOpen = false
    state.loginSentAt = null
    state.loginSentBeforeOpen = false
    state.socketConnectingAt = null
    state.rxBuffer = ""
    state.statusQuerySentAt = null
    state.socketUpSince = null
}

def updated() {
    debugLog("updated: applying settings")
    if (settings.enableDebugLogging) {
        runIn(1800, "disableDebugLogging", [overwrite: true])
    }
    state.intentionalClose = false
    if (!settings.userName || !settings.password) {
        // B22: blanking credentials is a full stop, not just a
        // status change. Close the socket, drop tokens, stop the
        // loops, and mark children unknown; a stale socket must not
        // keep controlling/reporting on the old account.
        warnLog("updated: Cync email/password blanked; closing socket and clearing session")
        unschedule()
        closeSocket()
        resetSocketState()
        clearTokens()
        state.credHash = null
        state.devices = [:]
        state.pendingCommands = [:]
        state.reconnectPending = false
        state.nextReconnectAt = null
        setConnectionStatus("offline")
        propagateChildAvailability("unknown")
        return
    }
    // Only drop cached tokens when the credentials actually changed.
    // Saving an unrelated preference (logging, the command gate) must
    // not force a re-login, which could trigger another 2FA email.
    // B5: a null stored hash with tokens in hand also counts as a
    // change (tokens from an unknown credential set), and cleanup
    // covers every per-account scrap, not just the tokens.
    String credHash = credentialHash()
    boolean credsChanged = (state.credHash != credHash) &&
        (state.credHash != null || state.accessToken || state.authorize)
    if (credsChanged) {
        infoLog("updated: credentials changed, dropping cached session")
        clearTokens()
        closeSocket()
        resetSocketState()
        state.devices = [:]
        state.lastTwoFactorUsedHash = null
        state.twoFactorRequestedAt = null
        state.lastTokenRefreshFailAt = null
        state.pendingCommands = [:]
        state.noAckFailures = 0
        state.noAckRefreshTried = false
        state.reconnectAttempt = 0
        state.reconnectPending = false
        state.nextReconnectAt = null
        propagateChildAvailability("unknown")
    }
    state.credHash = credHash
    startLoops()
    ensureSession()
    debugLog("updated: settings applied")
}

def uninstalled() {
    infoLog("uninstalled: closing Cync socket")
    state.intentionalClose = true
    unschedule()
    if (state.loginAcked) {
        try { interfaces.rawSocket.sendMessage(GOODBYE_PACKET_HEX) } catch (Exception ignored) { }
    }
    closeSocket()
}

def disableDebugLogging() {
    if (settings.enableDebugLogging) {
        device.updateSetting("enableDebugLogging", [value: "false", type: "bool"])
        infoLog("Debug logging disabled after 30 minutes")
    }
}

private def startLoops() {
    // Self-rescheduling runIn chains (overwrite) rather than cron-style
    // schedules, so initialize()/updated() can restart them cleanly.
    runIn(HEARTBEAT_SECONDS, "heartbeat", [overwrite: true])
    runIn(STATUS_POLL_SECONDS, "statusPoll", [overwrite: true])
}

/**
 * Make sure we have tokens, a device list, and a socket. Called from
 * initialize()/updated()/refresh(). Each step is skipped when its
 * result is already in hand, so this is safe to call repeatedly and
 * does not turn into a login storm.
 */
private def ensureSession() {
    if (!state.accessToken || !state.authorize || !state.userId) {
        if (!login()) {
            return
        }
    } else {
        refreshTokenIfNeeded(false)
    }
    if (!state.devices) {
        try {
            discoverDevices()
        } catch (Exception e) {
            // B7: discovery failure must not prevent the socket.
            errorLog("ensureSession: discovery threw ${e.message}; continuing to socket connect")
        }
    }
    maybeConnectSocket()
}

/**
 * Connect unless already up/connecting, a reconnect timer is
 * pending, or backoff says wait (B9/B15). Returns true if a connect
 * was started.
 */
private boolean maybeConnectSocket() {
    if (state.loginAcked || state.socketConnecting || state.loginSentAt) {
        return false
    }
    if (state.reconnectPending) {
        return false
    }
    long nextAt = (state.nextReconnectAt ?: 0L) as long
    if (nextAt > now()) {
        return false
    }
    if (!state.authorize || !state.userId) {
        return false
    }
    connectSocket()
    return true
}

def refresh() {
    debugLog("refresh: called")
    if (!settings.userName || !settings.password) {
        warnLog("refresh: Cync email/password not set")
        setConnectionStatus("offline")
        return
    }
    startLoops()
    if (!state.accessToken || !state.authorize) {
        // Manual refresh is the sanctioned retry after a login/2FA
        // failure; automatic paths never loop on login.
        ensureSession()
        return
    }
    // B4: manual Refresh is the recovery path for a dead refresh
    // token. Force the attempt; on failure clear everything and do
    // a full REST login (2FA resend guard still applies inside).
    if (state.refreshToken && !refreshTokenIfNeeded(true)) {
        warnLog("refresh: token refresh failed; clearing session and logging in again")
        clearTokens()
        closeSocket()
        resetSocketState()
        ensureSession()
        return
    }
    try {
        discoverDevices()
    } catch (Exception e) {
        errorLog("refresh: discovery threw ${e.message}; continuing")
    }
    if (state.loginAcked) {
        queryStatus()
    } else {
        maybeConnectSocket()
    }
}

def reconnect() {
    infoLog("reconnect: manual reconnect requested")
    state.reconnectAttempt = 0
    state.reconnectPending = false
    state.nextReconnectAt = null
    unschedule("reconnectFromTimer")
    closeSocket()
    resetSocketState()
    if (state.refreshToken && !refreshTokenIfNeeded(true)) {
        // B4: dead refresh token means the authorize string is
        // likely stale too; full REST re-login instead of looping
        // socket connects that never get acknowledged.
        warnLog("reconnect: token refresh failed; clearing session and logging in again")
        clearTokens()
        ensureSession()
        return
    }
    if (state.accessToken && state.authorize) {
        connectSocket()
    } else {
        ensureSession()
    }
}

/**
 * B23: child refresh. Status query when up; when down, kick a
 * reconnect (respecting backoff) instead of silently doing nothing.
 */
def childRefresh() {
    if (state.loginAcked) {
        queryStatus()
    } else if (state.authorize && state.userId) {
        maybeConnectSocket()
    } else if (settings.userName && settings.password) {
        ensureSession()
    }
}

// ========== Authentication (OpenCync auth.py) ==========

private String credentialHash() {
    // Hash only, so state never holds a second copy of the password.
    return sha256Hex("${settings.userName}\n${settings.password}")
}

private String sha256Hex(String text) {
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes("UTF-8"))
    return digest.collect { String.format("%02x", it & 0xff) }.join()
}

private def clearTokens() {
    state.accessToken = null
    state.refreshToken = null
    state.authorize = null
    state.userId = null
    state.tokenExpiresAt = null
    state.authState = null
}

/**
 * Log in with email/password, or with the emailed two-factor code when
 * one is present in preferences and has not been used yet. On success
 * stores tokens + authorize string in state and returns true.
 *
 * Failure handling is deliberately quiet: connectionStatus shows
 * "2fa-required" or "error", the log says what to do next, and nothing
 * retries on its own. Saving preferences or pressing Refresh retries.
 */
private boolean login() {
    String code = settings.twoFactorCode?.trim()
    if (code && sha256Hex(code) != state.lastTwoFactorUsedHash) {
        return loginWithTwoFactor(code)
    }
    def resp = rawRequest("POST", "/v2/user_auth",
        [corp_id: GE_CORP_ID, email: settings.userName, password: settings.password], false)
    if (resp == null) {
        errorLog("login: request to Cync failed (network error)")
        state.authState = "error"
        setConnectionStatus("error")
        return false
    }
    if (resp.status == 200 && validLoginData(resp.data)) {
        storeLogin(resp.data)
        infoLog("login: logged in to Cync")
        return true
    }
    if (resp.status == 200) {
        // B19: a 200 missing fields is not a login; storing partial
        // tokens strands every later step.
        errorLog("login: user_auth returned 200 with incomplete login data; not storing it")
        state.authState = "error"
        setConnectionStatus("error")
        return false
    }
    Integer errCode = cyncErrorCode(resp.data)
    String errMsg = cyncErrorMsg(resp.data)
    if (errCode == ERR_USER_NOT_FOUND) {
        errorLog("login: no Cync account exists for this email address (${errMsg})")
        state.authState = "error"
        setConnectionStatus("error")
        return false
    }
    if (errCode == ERR_INVALID_PASSWORD) {
        errorLog("login: invalid Cync password (${errMsg})")
        state.authState = "error"
        setConnectionStatus("error")
        return false
    }
    if (resp.status != 400) {
        // B18: only HTTP 400 means two-factor required (OpenCync
        // raises TwoFactorRequiredError from BadRequestError only).
        // A 5xx/429/etc. must not email codes or claim 2FA state.
        errorLog("login: user_auth failed HTTP ${resp.status} (error ${errCode}: ${errMsg})")
        state.authState = "error"
        setConnectionStatus("error")
        return false
    }
    debugLog("login: user_auth returned HTTP 400 (error ${errCode}: ${errMsg}), assuming two-factor required")
    state.authState = "2fa-required"
    setConnectionStatus("2fa-required")
    long lastSent = (state.twoFactorRequestedAt ?: 0L) as long
    if (now() - lastSent >= TWO_FACTOR_RESEND_GUARD_MS) {
        requestTwoFactorCode()
    } else {
        warnLog("login: two-factor code required; a code was already emailed recently. Enter it in Preferences (twoFactorCode) and save, or run requestTwoFactorCode to resend.")
    }
    return false
}

private boolean loginWithTwoFactor(String code) {
    def resp = rawRequest("POST", "/v2/user_auth/two_factor",
        [corp_id: GE_CORP_ID, email: settings.userName, password: settings.password,
         two_factor: code, resource: 1], false)
    // B21: mark the code used only when the server actually
    // answered. A network failure (resp == null) never consumed
    // the code, and marking it used would force a resend round.
    if (resp != null) {
        state.lastTwoFactorUsedHash = sha256Hex(code)
    }
    if (resp != null && resp.status == 200 && validLoginData(resp.data)) {
        storeLogin(resp.data)
        infoLog("login: logged in to Cync with two-factor code")
        // Clear the spent code from preferences so it does not sit
        // there in plain text. The used-hash guard above makes this
        // safe even if updateSetting re-triggers updated().
        try {
            device.updateSetting("twoFactorCode", [value: "", type: "password"])
        } catch (Exception ignored) {
            warnLog("login: could not clear twoFactorCode preference; please clear it manually")
        }
        return true
    }
    Integer errCode = resp ? cyncErrorCode(resp.data) : null
    String errMsg = resp ? cyncErrorMsg(resp.data) : null
    if (errCode == ERR_INVALID_PASSWORD) {
        errorLog("login: invalid Cync password (${errMsg})")
    } else if (errCode == ERR_INVALID_TWO_FACTOR) {
        errorLog("login: invalid two-factor code (${errMsg}). Run requestTwoFactorCode for a fresh code, enter it in Preferences, and save.")
    } else {
        errorLog("login: two-factor login failed (HTTP ${resp?.status}, error ${errCode}: ${errMsg})")
    }
    state.authState = "error"
    setConnectionStatus("error")
    return false
}

def requestTwoFactorCode() {
    if (!settings.userName) {
        warnLog("requestTwoFactorCode: Cync email not set")
        return
    }
    def resp = rawRequest("POST", "/v2/two_factor/email/verifycode",
        [corp_id: GE_CORP_ID, email: settings.userName, local_lang: "en-us"], false)
    if (resp != null && resp.status >= 200 && resp.status < 300) {
        // B21: guard timestamp only on success, so a failed send
        // does not suppress the next attempt for 5 minutes.
        state.twoFactorRequestedAt = now()
        state.authState = "2fa-required"
        setConnectionStatus("2fa-required")
        warnLog("requestTwoFactorCode: code emailed. Enter it in Preferences (twoFactorCode) and save to finish logging in.")
    } else {
        errorLog("requestTwoFactorCode: request failed (HTTP ${resp?.status})")
        setConnectionStatus("error")
    }
}

/** B19: every field the driver depends on must be present. */
private boolean validLoginData(def data) {
    return data instanceof Map && data.access_token && data.refresh_token &&
        data.authorize && data.user_id != null && data.expire_in != null
}

private def storeLogin(Map data) {
    state.accessToken = data.access_token
    state.refreshToken = data.refresh_token
    state.authorize = data.authorize
    state.userId = (data.user_id as Number)?.longValue()
    long expireInSec = (data.expire_in as Number)?.longValue() ?: 0L
    state.tokenExpiresAt = now() + expireInSec * 1000L
    state.authState = "ok"
    state.credHash = credentialHash()
}

/**
 * Refresh the access token when it is inside the refresh window (or
 * when forced after a 401/403). The refresh response carries only new
 * tokens; the authorize string and user id from login are kept.
 * Returns true when a usable token is in hand afterwards.
 */
private boolean refreshTokenIfNeeded(boolean force) {
    if (!state.refreshToken) {
        return state.accessToken != null
    }
    long expiresAt = (state.tokenExpiresAt ?: 0L) as long
    if (!force && expiresAt - now() > TOKEN_REFRESH_WINDOW_MS) {
        return true
    }
    if (!force && state.lastTokenRefreshFailAt &&
        now() - (state.lastTokenRefreshFailAt as long) < 600000L) {
        // A dead refresh token must not turn the 30 s poll into a
        // request/log storm. Manual Refresh forces a full login.
        return false
    }
    def resp = rawRequest("POST", "/v2/user/token/refresh",
        [refresh_token: state.refreshToken], false)
    if (resp != null && resp.status == 200 && resp.data instanceof Map &&
        resp.data.access_token && resp.data.expire_in != null) {
        state.accessToken = resp.data.access_token
        if (resp.data.refresh_token) {
            state.refreshToken = resp.data.refresh_token
        }
        long expireInSec = (resp.data.expire_in as Number)?.longValue() ?: 0L
        state.tokenExpiresAt = now() + expireInSec * 1000L
        state.lastTokenRefreshFailAt = null
        debugLog("refreshTokenIfNeeded: access token refreshed")
        return true
    }
    // Refresh token dead (expired/revoked). Do not loop: surface it
    // and wait for a manual Refresh, which does a full login (and a
    // fresh 2FA round if the server asks). The socket's authorize
    // string may keep working meanwhile, so leave the socket alone.
    state.lastTokenRefreshFailAt = now()
    errorLog("refreshTokenIfNeeded: token refresh failed (HTTP ${resp?.status}); press Refresh to log in again")
    state.authState = "error"
    if (!state.loginAcked) {
        setConnectionStatus("error")
    }
    return false
}

private Integer cyncErrorCode(def data) {
    // B20: error may be a string/list in some responses; guard the
    // shape before dereferencing.
    def err = (data instanceof Map) ? data.error : null
    def code = (err instanceof Map) ? err.code : null
    return (code instanceof Number) ? code.intValue() : null
}

private String cyncErrorMsg(def data) {
    def err = (data instanceof Map) ? data.error : null
    def msg = (err instanceof Map) ? err.msg : null
    return (msg instanceof String && msg) ? msg : "no message"
}

// ========== Discovery (OpenCync cync.py refresh_home_info) ==========

/**
 * Fetch the account device list, then each home's mesh property, and
 * rebuild state.devices. Creates/updates a child for every light.
 * Non-light devices are recorded (they can route mesh commands) but
 * get no child in v1.
 */
def discoverDevices() {
    if (!state.accessToken || !state.userId) {
        warnLog("discoverDevices: not logged in")
        return false
    }
    refreshTokenIfNeeded(false)
    def resp = authedRequest("GET", "/v2/user/${state.userId}/subscribe/devices")
    if (resp == null || resp.status != 200 || !(resp.data instanceof List)) {
        errorLog("discoverDevices: device list request failed (HTTP ${resp?.status})")
        if (!state.loginAcked) {
            setConnectionStatus("error")
        }
        return false
    }
    List deviceInfo = resp.data as List
    List homes = deviceInfo.findAll { it instanceof Map && it.source == 5 }
    Map oldDevices = (state.devices ?: [:]) as Map
    if (homes.isEmpty() && !oldDevices.isEmpty()) {
        // B6: an empty home list against a known account is a
        // partial/odd response, not proof every device vanished.
        errorLog("discoverDevices: no homes in response but ${oldDevices.size()} device(s) known; keeping existing device list")
        return false
    }
    Map newDevices = [:]
    boolean partialFailure = false
    homes.each { home ->
        try {
            def propResp = authedRequest("GET", "/v2/product/${home.product_id}/device/${home.id}/property")
            if (propResp == null || propResp.status != 200 || !(propResp.data instanceof Map)) {
                // B6: keep this home's previously known devices and
                // report failure; never wipe state on a partial read.
                partialFailure = true
                errorLog("discoverDevices: property request failed for home '${home.name}' (HTTP ${propResp?.status}); keeping its known devices")
                oldDevices.values().findAll { it.homeId == (home.id as Number)?.longValue() }
                    .each { newDevices[it.key] = it }
                return
            }
            List bulbs = (propResp.data.bulbsArray ?: []) as List
            bulbs.each { mesh ->
                // B7: one bad record / child creation must not abort
                // discovery of everything after it.
                try {
                    Map dev = buildDeviceRecord(home, mesh, deviceInfo, oldDevices)
                    if (dev == null) {
                        return
                    }
                    newDevices[dev.key] = dev
                    if (dev.isLight) {
                        findOrCreateChild(dev)
                    } else {
                        debugLog("discoverDevices: '${dev.name}' type ${dev.typeId} is not a light; recorded for routing, no child created")
                    }
                } catch (Exception e) {
                    partialFailure = true
                    errorLog("discoverDevices: failed on one device in home '${home.name}': ${e.message}; continuing")
                }
            }
        } catch (Exception e) {
            partialFailure = true
            errorLog("discoverDevices: home '${home.name}' failed: ${e.message}; keeping its known devices")
            oldDevices.values().findAll { it.homeId == (home.id as Number)?.longValue() }
                .each { newDevices[it.key] = it }
        }
    }
    state.devices = newDevices
    int lightCount = newDevices.values().count { it.isLight }
    sendEvent(name: "deviceCount", value: lightCount)
    if (!partialFailure) {
        sendEvent(name: "lastDiscovery", value: new Date().format("yyyy-MM-dd HH:mm:ss"))
    }
    infoLog("discoverDevices: ${homes.size()} home(s), ${newDevices.size()} device(s), ${lightCount} light(s)${partialFailure ? ' (PARTIAL FAILURE)' : ''}")
    // Children for devices that vanished from the account are left in
    // place (deleting user devices unasked is worse); they just stop
    // updating. The log line below is the tell.
    getChildDevices()?.each { child ->
        String key = child.currentValue("cyncDeviceKey")
        if (key && !newDevices.containsKey(key)) {
            warnLog("discoverDevices: child '${child.displayName}' (${key}) no longer appears in the Cync account; leaving it in place")
        }
    }
    return !partialFailure
}

private Map buildDeviceRecord(Map home, Map mesh, List deviceInfo, Map oldDevices) {
    if (mesh.deviceID == null) {
        return null
    }
    long homeId = (home.id as Number).longValue()
    long meshRaw = (mesh.deviceID as Number).longValue()
    // OpenCync: mesh_device_id = deviceID % home_id, then
    // isolated_mesh_id = mesh_device_id % 1000 and
    // mesh_group_id = mesh_device_id / 1000. Commands and status are
    // addressed by the isolated id (plus group for power).
    long meshDeviceId = (homeId != 0L) ? (meshRaw % homeId) : meshRaw
    int isolatedMeshId = (int) (meshDeviceId % 1000L)
    int meshGroupId = (int) (meshDeviceId / 1000L)
    def matching = deviceInfo.find { it.id == mesh.switchID }
    boolean bluetoothOnly = (matching == null)
    String key = "${homeId}-${meshDeviceId}".toString()
    Map old = oldDevices[key] as Map
    Integer typeId = (mesh.deviceType instanceof Number) ? mesh.deviceType.intValue() : null
    return [
        key           : key,
        homeId        : homeId,
        homeName      : home.name,
        // Cloud device id used as the packet destination ("hub").
        // Bluetooth-only devices have none; commands for them route
        // through an online Wi-Fi device in the same home.
        cloudId       : bluetoothOnly ? null : (matching.id as Number)?.longValue(),
        meshDeviceId  : meshDeviceId,
        isolatedMeshId: isolatedMeshId,
        meshGroupId   : meshGroupId,
        name          : (mesh.displayName ?: "Cync Light ${isolatedMeshId}").toString(),
        typeId        : typeId,
        isLight       : (typeId != null && LIGHT_TYPE_IDS.contains(typeId)),
        // B16: only CAN_ACT_AS_WIFI_PROXY types can be addressed as
        // the packet hub; stored so routing never guesses.
        canProxy      : (typeId != null && WIFI_PROXY_TYPE_IDS.contains(typeId)),
        bluetoothOnly : bluetoothOnly,
        // Bluetooth-only devices have no cloud online flag; OpenCync
        // starts them online and lets status pages correct it.
        online        : bluetoothOnly ? true : (matching.is_online == true),
        wifiConnected : (old?.wifiConnected == true),
        isOn          : old?.isOn,
        brightness    : old?.brightness,
        colorModeByte : old?.colorModeByte,
        rgb           : old?.rgb
    ]
}

private String childDni(Map dev) {
    // Stable across parent-device recreation: home + mesh id is the
    // account-unique identity OpenCync uses (unique_id).
    return "jlupien-cync-${dev.homeId}-${dev.meshDeviceId}"
}

private def findOrCreateChild(Map dev) {
    String dni = childDni(dev)
    def child = getChildDevices()?.find { it.deviceNetworkId == dni }
    if (child == null) {
        child = addChildDevice("jlupien", "Cync Light", dni, [label: dev.name])
        infoLog("findOrCreateChild: created child '${dev.name}' (${dev.key}, type ${dev.typeId})")
    }
    child.setDeviceInfo([key: dev.key, name: dev.name, typeId: dev.typeId,
                         homeName: dev.homeName,
                         online: state.loginAcked ? dev.online : null])
    if (!state.loginAcked) {
        try { child.setOnline("unknown") } catch (Exception ignored) { }
    }
    return child
}

private def findChildForDevice(Map dev) {
    String dni = childDni(dev)
    return getChildDevices()?.find { it.deviceNetworkId == dni }
}

// ========== HTTP helpers ==========

/**
 * Authenticated REST call with one refresh-and-retry on 401/403
 * (OpenCync _send_user_request behavior).
 */
private def authedRequest(String method, String path) {
    def resp = rawRequest(method, path, null, true)
    if (resp != null && (resp.status == 401 || resp.status == 403)) {
        debugLog("authedRequest: HTTP ${resp.status} for ${path}, refreshing token and retrying")
        if (refreshTokenIfNeeded(true)) {
            resp = rawRequest(method, path, null, true)
        }
    }
    return resp
}

/**
 * One raw HTTP call. Returns [status: int, data: parsed body] or null
 * when the call itself threw. Request/response bodies are never
 * logged: login and refresh bodies carry credentials and tokens.
 */
private def rawRequest(String method, String path, Map body, boolean authed) {
    Map headers = ["Accept": "application/json"]
    if (authed && state.accessToken) {
        headers["Access-Token"] = state.accessToken
    }
    Map params = [
        uri        : "${REST_BASE}${path}",
        headers    : headers,
        contentType: "application/json",
        timeout    : HTTP_TIMEOUT
    ]
    if (body != null) {
        params.body = JsonOutput.toJson(body)
    }
    def result = null
    try {
        if (method == "POST") {
            httpPost(params) { resp ->
                result = [status: resp.status, data: normalizeBody(resp.data)]
            }
        } else {
            httpGet(params) { resp ->
                result = [status: resp.status, data: normalizeBody(resp.data)]
            }
        }
    } catch (groovyx.net.http.HttpResponseException e) {
        // Hubitat throws on non-2xx instead of calling the closure.
        // Recover status + body so callers can tell 2FA-required (400)
        // from auth expiry (401/403).
        def errorBody = null
        try {
            errorBody = normalizeBody(e.response?.data)
        } catch (Exception ignored) {
            // Some error responses have no parseable body.
        }
        debugLog("rawRequest: ${method} ${path} returned HTTP ${e.statusCode}")
        return [status: e.statusCode, data: errorBody]
    } catch (Exception e) {
        errorLog("rawRequest: ${method} ${path} threw ${e.message}")
        return null
    }
    return result
}

private def normalizeBody(def data) {
    if (data instanceof String && data.trim()) {
        try {
            return new JsonSlurper().parseText(data)
        } catch (Exception ignored) {
            return data
        }
    }
    return data
}

// ========== Socket management ==========

private def connectSocket() {
    if (!state.authorize || !state.userId) {
        debugLog("connectSocket: no authorize string yet, not connecting")
        return
    }
    // B9: a manual/heartbeat connect supersedes any pending
    // reconnect timer; leaving it armed caused double connects.
    unschedule("reconnectFromTimer")
    state.reconnectPending = false
    state.nextReconnectAt = null
    closeSocket()
    state.intentionalClose = false
    state.socketConnecting = true
    state.socketConnectingAt = now()
    state.socketOpen = false
    state.loginSentBeforeOpen = false
    state.loginAcked = false
    state.loginSentAt = null
    state.rxBuffer = ""
    state.statusQuerySentAt = null
    state.lastDataAt = now()
    setConnectionStatus("connecting")
    infoLog("connectSocket: connecting to ${TCP_HOST}:${TCP_PORT}")
    try {
        // ignoreSSLIssues: the server certificate is expired and its
        // name does not match (see header notes). byteInterface: true
        // means parse() receives hex strings and sendMessage() takes
        // hex strings.
        // Hubitat rawSocket signature is connect(Map options, String host, int port);
        // the (host, port, options) order throws No signature of method on the hub
        // (verified live 2026-12-14).
        interfaces.rawSocket.connect(
            [byteInterface: true, secureSocket: true, ignoreSSLIssues: true, keepAlive: true, bufferSize: 65536],
            TCP_HOST, TCP_PORT)
    } catch (Exception e) {
        errorLog("connectSocket: connect threw ${e.message}")
        state.socketConnecting = false
        state.socketConnectingAt = null
        scheduleReconnect()
        return
    }
    // The login packet goes out as soon as the socket reports
    // connected (socketStatus). This fallback covers rawSocket
    // variants that never deliver a usable status string; the login
    // watchdog in heartbeat() covers a login that goes nowhere.
    runIn(3, "sendLoginIfNeeded", [overwrite: true])
}

private def closeSocket() {
    state.loginAcked = false
    state.socketConnecting = false
    try {
        interfaces.rawSocket.close()
    } catch (Exception ignored) {
        // Closing an already-closed socket is fine.
    }
}

def sendLoginIfNeeded() {
    if (state.loginAcked || state.loginSentAt) {
        return
    }
    if (!state.socketConnecting && !state.socketOpen) {
        // B9: stale fallback timer from a dead connect attempt.
        debugLog("sendLoginIfNeeded: no connect in progress, ignoring stale timer")
        return
    }
    if (!state.authorize || !state.userId) {
        return
    }
    state.loginSentAt = now()
    state.loginSentBeforeOpen = !state.socketOpen
    // Never log this packet: it contains the authorize string.
    debugLog("sendLoginIfNeeded: sending login packet")
    try {
        interfaces.rawSocket.sendMessage(bytesToHex(buildLoginPacket()))
    } catch (Exception e) {
        errorLog("sendLoginIfNeeded: send threw ${e.message}")
        state.loginSentAt = null
        scheduleReconnect()
    }
}

def socketStatus(String message) {
    String msg = (message ?: "").toLowerCase()
    // Info level for now: the exact status strings rawSocket delivers
    // are unverified live, and they decide the login/reconnect logic.
    infoLog("socketStatus: ${message}")
    if (msg.contains("disconnect") || msg.contains("closed") ||
        msg.contains("closing") || msg.contains("error") || msg.contains("fail")) {
        // loginSentAt counts: a drop after connect but before the login
        // ack must still schedule a reconnect (code review 2026-12-14).
        boolean wasUp = state.loginAcked || state.socketConnecting || state.loginSentAt
        boolean wasAcked = state.loginAcked
        state.loginAcked = false
        state.socketConnecting = false
        state.socketConnectingAt = null
        state.socketOpen = false
        state.loginSentAt = null
        state.loginSentBeforeOpen = false
        state.socketUpSince = null
        if (wasUp && !wasAcked && !state.intentionalClose) {
            noteNoAckFailure("socket dropped before login ack")
        }
        if (wasUp && !state.intentionalClose) {
            propagateChildAvailability("unknown")
            warnLog("socketStatus: socket dropped (${message})")
            setConnectionStatus("offline")
            scheduleReconnect()
        }
    } else if (msg.contains("connect") || msg.contains("open")) {
        state.socketConnecting = false
        state.socketConnectingAt = null
        state.socketOpen = true
        if (state.loginSentBeforeOpen && !state.loginAcked) {
            // The 3 s fallback sent login before the socket was open;
            // that send may have been silently dropped, so resend now
            // that the socket is confirmed open.
            state.loginSentAt = null
            state.loginSentBeforeOpen = false
        }
        sendLoginIfNeeded()
    }
}

private def scheduleReconnect(int delayFloorSeconds = 0) {
    if (state.intentionalClose) {
        return
    }
    if (!state.authorize) {
        return
    }
    if (state.socketConnecting || state.loginSentAt) {
        return
    }
    if (state.reconnectPending && delayFloorSeconds == 0) {
        // B9: idempotent. Repeated drop notifications (socketStatus
        // + heartbeat + parse) must not each bump the attempt count.
        debugLog("scheduleReconnect: reconnect already pending, ignoring duplicate")
        return
    }
    int attempt = ((state.reconnectAttempt ?: 0) as int) + 1
    state.reconnectAttempt = attempt
    int delay = Math.min(RECONNECT_MAX_SECONDS,
        Math.max(delayFloorSeconds,
            RECONNECT_BASE_SECONDS * (1 << Math.min(attempt - 1, 5))))
    state.reconnectPending = true
    state.nextReconnectAt = now() + delay * 1000L
    warnLog("scheduleReconnect: reconnecting in ${delay}s (attempt ${attempt})")
    setConnectionStatus("offline")
    propagateChildAvailability("unknown")
    runIn(delay, "reconnectFromTimer", [overwrite: true])
}

def reconnectFromTimer() {
    state.reconnectPending = false
    state.nextReconnectAt = null
    if (state.intentionalClose || state.loginAcked ||
        state.socketConnecting || state.loginSentAt) {
        return
    }
    connectSocket()
}

/**
 * B4: count consecutive connects that never reach a login ack.
 * That pattern means the authorize string is stale (password
 * changed, session revoked) and socket retries will never succeed.
 * First escalation forces a token refresh; if connects still fail,
 * clear tokens and do a full REST login (2FA guard respected).
 */
private def noteNoAckFailure(String why) {
    int failures = ((state.noAckFailures ?: 0) as int) + 1
    state.noAckFailures = failures
    warnLog("noteNoAckFailure: ${why} (${failures} consecutive)")
    if (failures < 3) {
        return
    }
    state.noAckFailures = 0
    if (!state.noAckRefreshTried) {
        state.noAckRefreshTried = true
        warnLog("noteNoAckFailure: forcing token refresh before next connect")
        refreshTokenIfNeeded(true)
    } else {
        state.noAckRefreshTried = false
        warnLog("noteNoAckFailure: still no ack after refresh; clearing session for full REST re-login")
        clearTokens()
        closeSocket()
        resetSocketState()
        if (settings.userName && settings.password) {
            ensureSession()
        }
    }
}

/**
 * 20 s heartbeat chain: ping when logged in, plus the silence,
 * login-ack, and unanswered-status-query watchdogs from OpenCync.
 */
def heartbeat() {
    if (!settings.userName || !settings.password) {
        return  // B22: blanked credentials stop the chain.
    }
    runIn(HEARTBEAT_SECONDS, "heartbeat", [overwrite: true])
    long nowMs = now()
    if (state.loginAcked) {
        // B8: backoff resets only after stable uptime, not on ack.
        if (state.socketUpSince &&
            nowMs - (state.socketUpSince as long) >= STABLE_UPTIME_RESET_MS &&
            ((state.reconnectAttempt ?: 0) as int) > 0) {
            state.reconnectAttempt = 0
            debugLog("heartbeat: stable uptime reached, reconnect backoff reset")
        }
        long silentFor = nowMs - ((state.lastDataAt ?: nowMs) as long)
        if (silentFor > SILENCE_TIMEOUT_MS) {
            warnLog("heartbeat: no data from Cync server in ${(silentFor / 1000L) as long}s, dropping socket to reconnect")
            closeSocket()
            scheduleReconnect()
            return
        }
        if (state.statusQuerySentAt &&
            nowMs - (state.statusQuerySentAt as long) > STATUS_REPLY_TIMEOUT_MS) {
            warnLog("heartbeat: status query unanswered for over ${STATUS_REPLY_TIMEOUT_MS / 1000L}s, dropping socket to reconnect")
            state.statusQuerySentAt = null
            closeSocket()
            scheduleReconnect()
            return
        }
        try {
            interfaces.rawSocket.sendMessage(PING_PACKET_HEX)
        } catch (Exception e) {
            warnLog("heartbeat: ping send threw ${e.message}")
            closeSocket()
            scheduleReconnect()
        }
    } else if (state.loginSentAt &&
               nowMs - (state.loginSentAt as long) > LOGIN_ACK_TIMEOUT_MS) {
        warnLog("heartbeat: login not acknowledged in ${LOGIN_ACK_TIMEOUT_MS / 1000L}s, dropping socket to reconnect")
        state.loginSentAt = null
        closeSocket()
        noteNoAckFailure("login ack timeout")
        scheduleReconnect()
    } else if (state.socketConnecting && state.socketConnectingAt &&
               nowMs - (state.socketConnectingAt as long) > CONNECTING_TIMEOUT_MS) {
        // B3: connect that neither opens nor errors (rawSocket
        // alpha behavior) must not wedge the driver.
        warnLog("heartbeat: socket stuck connecting, dropping to reconnect")
        state.socketConnecting = false
        state.socketConnectingAt = null
        closeSocket()
        noteNoAckFailure("connect timeout")
        scheduleReconnect()
    } else if (!state.loginAcked && !state.socketConnecting && !state.loginSentAt) {
        // B3 self-heal: nothing up, nothing connecting, no timer
        // pending (e.g. state stranded by reboot/initialize).
        if (state.authorize && state.userId) {
            if (maybeConnectSocket()) {
                debugLog("heartbeat: self-heal reconnect started")
            }
        } else if (state.authState != "error" && state.authState != "2fa-required") {
            ensureSession()
        }
    }
}

/**
 * 30 s status poll chain. Status queries are read-only and always
 * allowed, including when allowControlCommands is off.
 */
def statusPoll() {
    if (!settings.userName || !settings.password) {
        return
    }
    runIn(STATUS_POLL_SECONDS, "statusPoll", [overwrite: true])
    if (state.accessToken) {
        refreshTokenIfNeeded(false)
    }
    if (state.loginAcked) {
        queryStatus()
    }
}

private def setConnectionStatus(String value) {
    if (device.currentValue("connectionStatus") != value) {
        sendEvent(name: "connectionStatus", value: value)
    }
}

// ========== Packet building (OpenCync packet_builder.py /
// inner_packet_builder.py). Bytes are List<Integer> 0-255 throughout;
// hex strings only at the rawSocket boundary. ==========

private List<Integer> buildLoginPacket() {
    List<Integer> authBytes = state.authorize.toString().getBytes("US-ASCII").collect { it & 0xff }
    List<Integer> payload = [PROTOCOL_VERSION]
    payload.addAll(be32((state.userId as Number).longValue()))
    payload.addAll(be16(authBytes.size()))
    payload.addAll(authBytes)
    payload.addAll([0x00, 0x00, 0x1e])
    return outerPacket(MSG_LOGIN, payload)
}

private List<Integer> buildProbePacket(long cloudId) {
    List<Integer> payload = be32(cloudId)
    payload.addAll(be16(nextPacketCounter()))
    payload.addAll([0x00, 0x02])
    return outerPacket(MSG_PROBE, payload)
}

private List<Integer> buildPipePacket(long cloudId, List<Integer> inner) {
    List<Integer> payload = be32(cloudId)
    payload.addAll(be16(nextPacketCounter()))
    payload.add(0x00)
    payload.addAll(inner)
    return outerPacket(MSG_PIPE, payload)
}

private List<Integer> outerPacket(int messageType, List<Integer> payload) {
    List<Integer> packet = [(messageType << 4) + PROTOCOL_VERSION]
    packet.addAll(be32(payload.size()))
    packet.addAll(payload)
    return packet
}

private int nextPacketCounter() {
    // B26: null-check explicitly (0 is falsy in Groovy) and wrap
    // 65535 -> 1, never emitting counter 0x0000.
    int counter = (state.packetCounter == null) ? 1 : (state.packetCounter as int)
    if (counter < 1 || counter > 65535) {
        counter = 1
    }
    state.packetCounter = (counter >= 65535) ? 1 : counter + 1
    return counter
}

private List<Integer> nextInnerSequence() {
    long seq = (state.innerSequence ?: 257L) as long
    state.innerSequence = (seq + 1L < 4294967295L) ? seq + 1L : 257L
    return le32(seq)
}

/**
 * Compile an inner pipe frame: 7e <seq LE32> <direction> <cmd>
 * <args length LE16> <args> <checksum> 7e, with literal 0x7e bytes
 * inside the frame escaped as 7d 5e. Command frames (power,
 * brightness, color, combo) repeat the sequence at the head of the
 * args; the status query does not.
 */
private List<Integer> innerFrame(int commandCode, List<Integer> commandBytes, boolean secondSequence) {
    List<Integer> seq = nextInnerSequence()
    List<Integer> args = []
    if (secondSequence) {
        args.addAll(seq)
    }
    args.addAll(commandBytes)
    List<Integer> body = [commandCode]
    body.addAll(le16(args.size()))
    body.addAll(args)
    int checksum = body.sum() % 256
    List<Integer> frameBody = []
    frameBody.addAll(seq)
    frameBody.add(PIPE_DIRECTION_REQUEST)
    frameBody.addAll(body)
    frameBody.add(checksum)
    List<Integer> encoded = []
    frameBody.each { int b ->
        if (b == 0x7e) {
            encoded.addAll([0x7d, 0x5e])
        } else {
            encoded.add(b)
        }
    }
    List<Integer> frame = [0x7e]
    frame.addAll(encoded)
    frame.add(0x7e)
    return frame
}

private List<Integer> queryStatusInner() {
    // limit ffff (all devices), offset 0000.
    return innerFrame(CMD_QUERY_STATUS_PAGES, [0x00, 0x00, 0xff, 0xff, 0x00, 0x00], false)
}

private List<Integer> powerInner(Map dev, boolean isOn) {
    int meshAddress = (dev.isolatedMeshId as int) + ((dev.meshGroupId as int) << 8)
    List<Integer> cmd = [0x00]
    cmd.addAll(le16(meshAddress))
    cmd.addAll([CMD_SET_POWER, 0x11, 0x02, isOn ? 1 : 0, 0x00, 0x00])
    return innerFrame(CMD_SET_POWER, cmd, true)
}

private List<Integer> brightnessInner(Map dev, int brightness) {
    List<Integer> cmd = [0x00]
    cmd.addAll(le16(dev.isolatedMeshId as int))
    cmd.addAll([CMD_SET_BRIGHTNESS, 0x11, 0x02, clamp(brightness, 0, 100)])
    return innerFrame(CMD_SET_BRIGHTNESS, cmd, true)
}

private List<Integer> colorTempInner(Map dev, int cyncTemp) {
    // Cync scale 1 (most blue/cool) to 100 (most orange/warm) per
    // OpenCync's docstring. OPEN QUESTION (review B1): Home
    // Assistant maps the scale the opposite way (1 = warm). Mapping
    // left as-is pending live read-only verification against a known
    // preset in the Cync app; do not flip without that check.
    List<Integer> cmd = [0x00]
    cmd.addAll(le16(dev.isolatedMeshId as int))
    cmd.addAll([CMD_SET_COLOR, 0x11, 0x02, 0x05, clamp(cyncTemp, 1, 100)])
    return innerFrame(CMD_SET_COLOR, cmd, true)
}

private List<Integer> rgbInner(Map dev, int r, int g, int b) {
    List<Integer> cmd = [0x00]
    cmd.addAll(le16(dev.isolatedMeshId as int))
    cmd.addAll([CMD_SET_COLOR, 0x11, 0x02, 0x04,
                clamp(r, 0, 255), clamp(g, 0, 255), clamp(b, 0, 255)])
    return innerFrame(CMD_SET_COLOR, cmd, true)
}

private List<Integer> comboInner(Map dev, boolean isOn, int brightness,
                                 Integer cyncTemp, List rgb) {
    List<Integer> cmd = [0x00]
    cmd.addAll(le16(dev.isolatedMeshId as int))
    cmd.addAll([CMD_COMBO, 0x11, 0x02, isOn ? 1 : 0, clamp(brightness, 0, 100)])
    if (cyncTemp != null) {
        cmd.add(clamp(cyncTemp, 1, 100))
        cmd.addAll([0, 0, 0])
    } else if (rgb != null) {
        cmd.add(0xfe)  // RGB mode marker
        cmd.addAll([clamp(rgb[0] as int, 0, 255), clamp(rgb[1] as int, 0, 255),
                    clamp(rgb[2] as int, 0, 255)])
    } else {
        cmd.add(0xff)  // leave color alone
        cmd.addAll([0, 0, 0])
    }
    return innerFrame(CMD_COMBO, cmd, true)
}

private int clamp(int value, int low, int high) {
    return Math.max(low, Math.min(high, value))
}

private List<Integer> be16(long value) {
    return [(int) ((value >> 8) & 0xff), (int) (value & 0xff)]
}

private List<Integer> be32(long value) {
    return [(int) ((value >> 24) & 0xff), (int) ((value >> 16) & 0xff),
            (int) ((value >> 8) & 0xff), (int) (value & 0xff)]
}

private List<Integer> le16(long value) {
    return [(int) (value & 0xff), (int) ((value >> 8) & 0xff)]
}

private List<Integer> le32(long value) {
    return [(int) (value & 0xff), (int) ((value >> 8) & 0xff),
            (int) ((value >> 16) & 0xff), (int) ((value >> 24) & 0xff)]
}

private String bytesToHex(List<Integer> bytes) {
    return bytes.collect { String.format("%02x", it & 0xff) }.join()
}

private List<Integer> hexToBytes(String hex) {
    List<Integer> bytes = []
    for (int i = 0; i + 1 < hex.length(); i += 2) {
        bytes.add(Integer.parseInt(hex.substring(i, i + 2), 16))
    }
    return bytes
}

private long readBe32(List<Integer> bytes, int offset) {
    return ((bytes[offset] as long) << 24) | ((bytes[offset + 1] as long) << 16) |
           ((bytes[offset + 2] as long) << 8) | (bytes[offset + 3] as long)
}

private int readBe16(List<Integer> bytes, int offset) {
    return ((bytes[offset] as int) << 8) | (bytes[offset + 1] as int)
}

private int readLe16(List<Integer> bytes, int offset) {
    return (bytes[offset] as int) | ((bytes[offset + 1] as int) << 8)
}

// ========== Sending: probe / status query (read-only) ==========

private boolean sendPacket(List<Integer> packet, String what) {
    if (!state.loginAcked) {
        debugLog("sendPacket: not logged in to socket, dropping ${what}")
        return false
    }
    try {
        interfaces.rawSocket.sendMessage(bytesToHex(packet))
        return true
    } catch (Exception e) {
        warnLog("sendPacket: ${what} send threw ${e.message}")
        closeSocket()
        scheduleReconnect()
        return false
    }
}

private def probeDevices() {
    Map devices = (state.devices ?: [:]) as Map
    devices.values().each { dev ->
        // Bluetooth-only devices have no cloud id; probing their
        // stand-in id would be probing an id the server never issued.
        if (!dev.bluetoothOnly && dev.cloudId != null) {
            sendPacket(buildProbePacket(dev.cloudId as long), "probe ${dev.name}")
        }
    }
}

/**
 * Ask each home's hub for a status page. Read-only; always allowed.
 * Also called by child refresh() and after control commands.
 */
def queryStatus() {
    if (!state.loginAcked) {
        debugLog("queryStatus: socket not logged in, skipping")
        return
    }
    Map devices = (state.devices ?: [:]) as Map
    Set homeIds = devices.values().collect { it.homeId } as Set
    boolean sentAny = false
    homeIds.each { homeId ->
        // B10: query through every Wi-Fi-confirmed proxy hub in the
        // home (a hub's page covers at most part of the mesh);
        // fall back to a single picked hub when none confirmed yet.
        List hubIds = devices.values().findAll {
            it.homeId == homeId && it.wifiConnected && it.cloudId != null && canProxy(it)
        }.collect { it.cloudId as Long }
        if (hubIds.isEmpty()) {
            Long hubId = pickHubCloudId(homeId as long, null)
            if (hubId != null) {
                hubIds = [hubId]
            }
        }
        if (hubIds.isEmpty()) {
            debugLog("queryStatus: no hub candidate in home ${homeId}")
        }
        hubIds.each { Long hubId ->
            if (sendPacket(buildPipePacket(hubId, queryStatusInner()), "status query")) {
                sentAny = true
            }
        }
    }
    if (sentAny && !state.statusQuerySentAt) {
        // Measured from the oldest unanswered query so steady polling
        // cannot keep pushing the watchdog deadline back.
        state.statusQuerySentAt = now()
    }
}

/**
 * Choose a cloud device id to address packets to in a home: the
 * target itself when it has one, else a Wi-Fi-connected device, else
 * one the cloud lists online, else any with a cloud id.
 */
private Long pickHubCloudId(long homeId, Map target) {
    if (target != null && target.cloudId != null) {
        return target.cloudId as Long
    }
    Map devices = (state.devices ?: [:]) as Map
    List inHome = devices.values().findAll { it.homeId == homeId && it.cloudId != null }
    // B16: prefer devices that can actually proxy; online fallback
    // keeps single-device homes (the Neon itself) working before
    // probe results land.
    def pick = inHome.find { it.wifiConnected && canProxy(it) } ?:
               inHome.find { it.online && canProxy(it) } ?:
               inHome.find { it.wifiConnected } ?:
               inHome.find { it.online } ?:
               (inHome ? inHome[0] : null)
    return pick ? (pick.cloudId as Long) : null
}

private boolean canProxy(Map dev) {
    if (dev.canProxy != null) {
        return dev.canProxy == true
    }
    // Records stored before 1.1.0 have no canProxy flag.
    return dev.typeId != null && WIFI_PROXY_TYPE_IDS.contains(dev.typeId as int)
}

// ========== Commands from child devices ==========

/**
 * Send one control command for a child light. cmd is one of:
 *   [type: "power", isOn: bool]
 *   [type: "brightness", level: 0-100]
 *   [type: "colorTemp", cyncTemp: 1-100]
 *   [type: "rgb", r: 0-255, g: 0-255, b: 0-255]
 *   [type: "combo", isOn: bool, level: 0-100,
 *    cyncTemp: 1-100 (optional), rgb: [r,g,b] (optional)]
 * Returns true only when the packet was handed to the socket.
 * Refused outright while allowControlCommands is off.
 */
boolean sendLightCommand(String deviceKey, Map cmd) {
    Map devices = (state.devices ?: [:]) as Map
    Map dev = devices[deviceKey] as Map
    if (dev == null) {
        errorLog("sendLightCommand: unknown device key ${deviceKey}")
        return false
    }
    if (settings.allowControlCommands != true) {
        warnLog("sendLightCommand: BLOCKED ${cmd.type} for '${dev.name}' - allowControlCommands is off (read-only mode)")
        return false
    }
    if (!dev.isLight) {
        // B17 interim gate: only lights get children/commands in v1.
        warnLog("sendLightCommand: '${dev.name}' type ${dev.typeId} is not a supported light; refusing")
        return false
    }
    if (!state.loginAcked) {
        // B15: queue the latest command per device for replay on
        // login ack (gate rechecked then). Immediate connect only
        // when backoff allows; never jump a pending timer.
        Map queue = (state.pendingCommands ?: [:]) as Map
        queue[deviceKey] = [cmd: cmd, queuedAt: now()]
        state.pendingCommands = queue
        warnLog("sendLightCommand: socket not logged in, queued ${cmd.type} for '${dev.name}'")
        maybeConnectSocket()
        return true
    }
    return dispatchLightCommand(dev, cmd)
}

private boolean dispatchLightCommand(Map dev, Map cmd) {
    Map devices = (state.devices ?: [:]) as Map
    List<Integer> inner
    switch (cmd.type) {
        case "power":
            inner = powerInner(dev, cmd.isOn == true)
            break
        case "brightness":
            inner = brightnessInner(dev, (cmd.level as Number).intValue())
            break
        case "colorTemp":
            inner = colorTempInner(dev, (cmd.cyncTemp as Number).intValue())
            break
        case "rgb":
            inner = rgbInner(dev, (cmd.r as Number).intValue(),
                             (cmd.g as Number).intValue(), (cmd.b as Number).intValue())
            break
        case "combo":
            inner = comboInner(dev, cmd.isOn == true, (cmd.level as Number).intValue(),
                               (cmd.cyncTemp != null) ? (cmd.cyncTemp as Number).intValue() : null,
                               cmd.rgb as List)
            break
        default:
            errorLog("sendLightCommand: unknown command type ${cmd.type}")
            return false
    }
    // Route through the target itself plus every Wi-Fi-connected hub
    // in the home (OpenCync does the same: a hub only reaches the
    // part of the mesh in range, and absolute-state commands are
    // safe to deliver more than once).
    Set hubIds = [] as Set
    Long primary = pickHubCloudId(dev.homeId as long, dev)
    if (primary != null) {
        hubIds.add(primary)
    }
    devices.values().findAll {
        it.homeId == dev.homeId && it.wifiConnected && it.cloudId != null && canProxy(it)
    }.each { hubIds.add(it.cloudId as Long) }
    if (hubIds.isEmpty()) {
        warnLog("sendLightCommand: no hub available in home ${dev.homeId} for '${dev.name}'")
        return false
    }
    boolean sent = false
    hubIds.each { long hubId ->
        if (sendPacket(buildPipePacket(hubId, inner), "${cmd.type} ${dev.name}")) {
            sent = true
        }
    }
    if (sent && cmd.alsoPower == true) {
        // B13 fallback: attribute packet plus explicit power packet
        // as one queued unit, when current level is unknown and a
        // combo would have to invent a brightness.
        boolean powerSent = false
        hubIds.each { long hubId ->
            if (sendPacket(buildPipePacket(hubId, powerInner(dev, true)), "power ${dev.name}")) {
                powerSent = true
            }
        }
        sent = powerSent
    }
    if (sent) {
        infoLog("sendLightCommand: sent ${cmd.type} to '${dev.name}' via ${hubIds.size()} hub(s)")
        // Confirm from the device shortly after; pushed PIPE_SYNC /
        // SYNC updates usually arrive first and overwrite the child's
        // optimistic state either way.
        runIn(3, "queryStatus", [overwrite: true])
    }
    return sent
}

/**
 * B15: replay queued offline commands after login ack. Gate is
 * rechecked; anything older than 2 minutes is dropped, since a
 * stale "turn on" firing late is worse than a dropped command.
 */
private def replayQueuedCommands() {
    Map queue = (state.pendingCommands ?: [:]) as Map
    if (queue.isEmpty()) {
        return
    }
    state.pendingCommands = [:]
    Map devices = (state.devices ?: [:]) as Map
    queue.each { String key, Map entry ->
        Map dev = devices[key] as Map
        long age = now() - ((entry.queuedAt ?: 0L) as long)
        if (dev == null) {
            warnLog("replayQueuedCommands: dropping queued command for unknown device ${key}")
        } else if (age > QUEUED_COMMAND_MAX_AGE_MS) {
            warnLog("replayQueuedCommands: dropping stale queued ${entry.cmd.type} for '${dev.name}' (${(age / 1000L) as long}s old)")
        } else if (settings.allowControlCommands != true) {
            warnLog("replayQueuedCommands: BLOCKED queued ${entry.cmd.type} for '${dev.name}' - allowControlCommands is off")
        } else {
            infoLog("replayQueuedCommands: replaying queued ${entry.cmd.type} for '${dev.name}'")
            dispatchLightCommand(dev, entry.cmd as Map)
        }
    }
}

/** B11: tell every child its availability; never fake switch state. */
private def propagateChildAvailability(String value) {
    getChildDevices()?.each { child ->
        try {
            child.setOnline(value)
        } catch (Exception ignored) {
            // Child driver older than 1.1.0 during staged install.
        }
    }
}

// ========== Receiving (OpenCync packet_parser.py / tcp_manager.py) ==========

/**
 * rawSocket entry point. With byteInterface: true, message is a hex
 * string. TCP is a stream, so packets may arrive split or coalesced;
 * buffer hex in state and peel off complete outer packets
 * (1 info byte + 4-byte big-endian payload length + payload).
 */
def parse(String message) {
    if (!message) {
        return
    }
    state.lastDataAt = now()
    String buffer = ((state.rxBuffer ?: "") as String) + message.toLowerCase().replaceAll("[^0-9a-f]", "")
    if (buffer.length() > RX_BUFFER_MAX_HEX) {
        warnLog("parse: receive buffer overflow (${buffer.length()} hex chars), resetting and reconnecting")
        state.rxBuffer = ""
        closeSocket()
        scheduleReconnect()
        return
    }
    while (buffer.length() >= 10) {
        long payloadLength = Long.parseLong(buffer.substring(2, 10), 16)
        long totalHex = (5L + payloadLength) * 2L
        if (payloadLength > 1048576L) {
            warnLog("parse: implausible payload length ${payloadLength}, stream desynchronized; reconnecting")
            buffer = ""
            closeSocket()
            scheduleReconnect()
            break
        }
        if (buffer.length() < totalHex) {
            break  // incomplete packet, wait for more
        }
        String packetHex = buffer.substring(0, (int) totalHex)
        buffer = buffer.substring((int) totalHex)
        try {
            handlePacket(hexToBytes(packetHex))
        } catch (Exception e) {
            // One bad packet must not kill the stream (OpenCync skips
            // unrecognized packets the same way).
            debugLog("parse: skipping unrecognized packet (${e.message})")
        }
    }
    state.rxBuffer = buffer
}

private def handlePacket(List<Integer> packet) {
    if (packet.size() < 5) {
        return
    }
    int messageType = (packet[0] >> 4) & 0x0f
    int version = packet[0] & 0x07
    List<Integer> payload = packet.subList(5, packet.size())
    switch (messageType) {
        case MSG_LOGIN:
            state.loginAcked = true
            state.socketConnecting = false
            state.socketConnectingAt = null
            state.loginSentAt = null
            state.socketUpSince = now()
            state.noAckFailures = 0
            state.noAckRefreshTried = false
            // B8: reconnectAttempt NOT reset here; heartbeat resets
            // it only after stable uptime, so a DISCONNECT fight
            // escalates instead of restarting at 10 s every ack.
            setConnectionStatus("online")
            infoLog("handlePacket: Cync socket login acknowledged")
            // B10: wifiConnected is per-connection evidence; clear
            // it and let this connection's probes re-establish it.
            Map devs = (state.devices ?: [:]) as Map
            devs.values().each { it.wifiConnected = false }
            state.devices = devs
            probeDevices()
            queryStatus()
            replayQueuedCommands()
            break
        case MSG_PROBE:
            // Version 0 probe replies are not a Wi-Fi confirmation.
            if (version != 0 && payload.size() >= 4) {
                markWifiConnected(readBe32(payload, 0))
            }
            break
        case MSG_SYNC:
            parseSyncPacket(payload)
            break
        case MSG_PIPE:
        case MSG_PIPE_SYNC:
            parsePipePacket(payload, messageType)
            break
        case MSG_DISCONNECT:
            // Server kicked us, most likely because another client
            // (Home Assistant, a second driver copy) logged in on the
            // same account. Backoff reconnect; do not fight at full
            // speed.
            warnLog("handlePacket: server sent DISCONNECT (another client on this account?); will reconnect with backoff")
            state.loginAcked = false
            state.loginSentAt = null
            state.socketUpSince = null
            closeSocket()
            propagateChildAvailability("unknown")
            // B8: DISCONNECT floor escalates 60 s -> 300 s across
            // consecutive kicks (attempt count survives acks until
            // stable uptime, see heartbeat).
            int kickAttempt = ((state.reconnectAttempt ?: 0) as int) + 1
            int floor = Math.min(RECONNECT_MAX_SECONDS, 60 * (1 << Math.min(kickAttempt - 1, 3)))
            scheduleReconnect(floor)
            break
        case MSG_PING:
            // Heartbeat reply; lastDataAt already updated in parse().
            break
        default:
            debugLog("handlePacket: ignoring message type ${messageType}")
            break
    }
}

private def markWifiConnected(long cloudId) {
    Map devices = (state.devices ?: [:]) as Map
    boolean changed = false
    devices.values().each { dev ->
        if (dev.cloudId != null && (dev.cloudId as long) == cloudId && !dev.wifiConnected) {
            dev.wifiConnected = true
            changed = true
            debugLog("markWifiConnected: '${dev.name}' confirmed on Wi-Fi")
        }
    }
    if (changed) {
        state.devices = devices
    }
}

/**
 * SYNC push: payload is hub cloud id (BE32), then 01 01 06, then a
 * list of entries, each a 1-byte marker, 2-byte length (low 12 bits),
 * and that many state bytes: [meshId, on/off, brightness, colorMode,
 * r, g, b, ...]. A hub reports several devices in one packet.
 */
private def parseSyncPacket(List<Integer> payload) {
    if (payload.size() < 7) {
        return
    }
    long hubCloudId = readBe32(payload, 0)
    Map devices = (state.devices ?: [:]) as Map
    def hub = devices.values().find { it.cloudId != null && (it.cloudId as long) == hubCloudId }
    if (hub == null) {
        // B26: unknown hub; mesh ids are only meaningful within a
        // home, so cross-home guessing can apply state to the
        // wrong light. Ignore.
        debugLog("parseSyncPacket: unknown hub ${hubCloudId}, ignoring")
        return
    }
    if (hub.typeId != null && NO_MESH_TYPE_IDS.contains(hub.typeId as int)) {
        debugLog("parseSyncPacket: hub '${hub.name}' type ${hub.typeId} has no mesh, ignoring")
        return
    }
    if (!(payload[4] == 0x01 && payload[5] == 0x01 && payload[6] == 0x06)) {
        debugLog("parseSyncPacket: unrecognized SYNC layout, ignoring")
        return
    }
    List<Integer> rest = payload.subList(7, payload.size())
    while (rest.size() > 3) {
        int infoLength = readBe16(rest, 1) & 0x0fff
        if (rest.size() < infoLength + 3) {
            break
        }
        List<Integer> entry = rest.subList(3, infoLength + 3)
        rest = rest.subList(infoLength + 3, rest.size())
        if (entry.size() < 7) {
            continue
        }
        int meshId = entry[0]
        devicesForHubMesh(hubCloudId, meshId).each { dev ->
            if (dev.isLight) {
                applyLightState(dev, entry[1] != 0, entry[2], entry[3],
                                [entry[4], entry[5], entry[6]], null)
            }
        }
    }
}

/**
 * PIPE / PIPE_SYNC: payload is hub cloud id (BE32), packet counter
 * (BE16), one zero byte, then a 7e-delimited inner frame.
 */
private def parsePipePacket(List<Integer> payload, int messageType) {
    if (payload.size() <= 7 || payload[7] != 0x7e) {
        debugLog("parsePipePacket: no inner frame, ignoring")
        return
    }
    long hubCloudId = readBe32(payload, 0)
    List<Integer> frame = payload.subList(7, payload.size())
    if (frame.size() < 2 || frame[frame.size() - 1] != 0x7e) {
        debugLog("parsePipePacket: inner frame missing delimiters, ignoring")
        return
    }
    // Strip delimiters and unescape 7d 5e back to 7e.
    List<Integer> inner = []
    List<Integer> raw = frame.subList(1, frame.size() - 1)
    for (int i = 0; i < raw.size(); i++) {
        if (raw[i] == 0x7d && i + 1 < raw.size() && raw[i + 1] == 0x5e) {
            inner.add(0x7e)
            i++
        } else {
            inner.add(raw[i])
        }
    }
    // Layout: seq LE32, direction, command, args length LE16, args,
    // checksum (sum of command..args-end mod 256).
    if (inner.size() < 9) {
        return
    }
    int commandCode = inner[5]
    int dataLength = readLe16(inner, 6)
    int checksum = inner[inner.size() - 1]
    int computed = inner.subList(5, inner.size() - 1).sum() % 256
    if (computed != checksum) {
        debugLog("parsePipePacket: inner checksum mismatch, ignoring")
        return
    }
    if (inner.size() < 8 + dataLength) {
        debugLog("parsePipePacket: inner frame shorter than declared length, ignoring")
        return
    }
    List<Integer> data = inner.subList(8, 8 + dataLength)
    switch (commandCode) {
        case CMD_QUERY_STATUS_PAGES:
            // B26: only a real PIPE reply clears the status-query
            // watchdog; a PIPE_SYNC push proves nothing about the
            // query path.
            if (messageType == MSG_PIPE) {
                state.statusQuerySentAt = null
            }
            parseStatusPages(hubCloudId, data)
            break
        case CMD_DEVICE_STATUS:
            parseDeviceStatus(hubCloudId, data)
            break
        default:
            debugLog("parsePipePacket: ignoring inner command 0x${Integer.toHexString(commandCode)}")
            break
    }
}

/**
 * Status page: device count LE16 at data[4..5], then 24-byte entries
 * from data[6]: mesh id LE16 at [0..1], online at [3], on/off at
 * [8], brightness at [12], color mode at [16], RGB at [20..22].
 * Other payloads share this command code; anything too short to be a
 * real page is ignored, and a device missing from a page is NOT
 * marked offline (a hub returns at most 15 devices per page).
 */
private def parseStatusPages(long hubCloudId, List<Integer> data) {
    if (data.size() < 6) {
        return
    }
    int deviceCount = readLe16(data, 4)
    List<Integer> rest = data.subList(6, data.size())
    if (rest.size() < deviceCount * 24) {
        debugLog("parseStatusPages: not a status page (count ${deviceCount}, ${rest.size()} bytes), ignoring")
        return
    }
    for (int i = 0; i < deviceCount; i++) {
        List<Integer> entry = rest.subList(i * 24, i * 24 + 24)
        int meshId = readLe16(entry, 0)
        devicesForHubMesh(hubCloudId, meshId).each { dev ->
            if (dev.isLight) {
                applyLightState(dev, entry[8] != 0, entry[12], entry[16],
                                [entry[20], entry[21], entry[22]], entry[3] != 0)
            }
        }
    }
}

/**
 * Single-device status push (PIPE_SYNC). Observed 19-byte layout:
 * [0] counter, [1..2] 22 11, [3..4] mesh id LE, [5..6] mesh id
 * again, [7..9] db 11 02, [10] unknown, [11] on/off, [12]
 * brightness, [13] color mode, [14..16] RGB, [17..18] 00 00.
 * Anything not in that shape is ignored.
 */
private def parseDeviceStatus(long hubCloudId, List<Integer> data) {
    if (data.size() < 17 ||
        !(data[1] == 0x22 && data[2] == 0x11) ||
        !(data[7] == 0xdb && data[8] == 0x11 && data[9] == 0x02)) {
        debugLog("parseDeviceStatus: unrecognized layout, ignoring")
        return
    }
    int meshId = readLe16(data, 3)
    devicesForHubMesh(hubCloudId, meshId).each { dev ->
        if (dev.isLight) {
            applyLightState(dev, data[11] != 0, data[12], data[13],
                            [data[14], data[15], data[16]], null)
        }
    }
}

/**
 * Devices in the same home as the reporting hub with the given
 * isolated mesh id. Mesh ids are only unique within a home, hence
 * the hub scoping; an unknown hub id falls back to matching across
 * homes (single-home accounts, the common case).
 */
private List devicesForHubMesh(long hubCloudId, int isolatedMeshId) {
    Map devices = (state.devices ?: [:]) as Map
    def hub = devices.values().find { it.cloudId != null && (it.cloudId as long) == hubCloudId }
    List matches = devices.values().findAll { (it.isolatedMeshId as int) == isolatedMeshId }
    if (hub != null) {
        matches = matches.findAll { it.homeId == hub.homeId }
    }
    if (matches.isEmpty()) {
        debugLog("devicesForHubMesh: no device for mesh id ${isolatedMeshId} (hub ${hubCloudId})")
    }
    return matches
}

private def applyLightState(Map dev, boolean isOn, Integer brightness,
                            Integer colorModeByte, List rgb, Boolean online) {
    Map devices = (state.devices ?: [:]) as Map
    Map stored = devices[dev.key] as Map
    if (stored != null) {
        stored.isOn = isOn
        if (brightness != null) stored.brightness = brightness
        if (colorModeByte != null) stored.colorModeByte = colorModeByte
        if (rgb != null) stored.rgb = rgb
        if (online != null) stored.online = online
        state.devices = devices
    }
    def child = findChildForDevice(dev)
    if (child != null) {
        // A state report over the live socket proves reachability
        // even when the packet carries no explicit online flag.
        Boolean effectiveOnline = (online != null) ? online :
            (state.loginAcked ? true : null)
        child.applyState([isOn: isOn, brightness: brightness,
                          colorModeByte: colorModeByte, rgb: rgb, online: effectiveOnline])
    }
    debugLog("applyLightState: '${dev.name}' on=${isOn} brightness=${brightness} colorMode=${colorModeByte} rgb=${rgb} online=${online}")
}

// ========== Logging ==========

def debugLog(String message) {
    if (settings.enableDebugLogging) {
        log.debug "${device.displayName}: ${message}"
    }
}

def infoLog(String message) {
    if (settings.enableInfoLogging != false) {
        log.info "${device.displayName}: ${message}"
    }
}

def warnLog(String message) {
    if (settings.enableWarnLogging != false) {
        log.warn "${device.displayName}: ${message}"
    }
}

def errorLog(String message) {
    if (settings.enableErrorLogging != false) {
        log.error "${device.displayName}: ${message}"
    }
}
