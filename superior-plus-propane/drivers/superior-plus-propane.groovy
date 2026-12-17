/**
 *  Superior Plus Propane (US) driver for Hubitat
 *
 *  Reads tank level from the Superior Plus Propane US customer portal
 *  (mysuperioraccountlogin.com) so the reading lands in Hubitat as device
 *  attributes, where rules, dashboards, and an event logger can
 *  build the history the portal itself does not keep.
 *
 *  Portal flow (ASP.NET, no JSON API; HTML scrape):
 *    1. GET  /Account/Login?ReturnUrl=%2F
 *       Harvest the hidden __RequestVerificationToken field and the
 *       antiforgery cookie the response sets.
 *    2. POST /Account/Login?ReturnUrl=%2F  (form fields
 *       __RequestVerificationToken, EmailAddress, Password,
 *       RememberMe=true, with the cookies from step 1).
 *       Success redirects away from the login page and sets the auth
 *       cookie; failure re-renders the login form.
 *    3. GET  /  and GET /Customers
 *       The tank page stays empty until the session has visited these
 *       ("session settling"); skipping them yields an empty tank list.
 *    4. GET  /Tank
 *       One div.tank-row per tank entry: address cell (.col-md-2), size
 *       cell (.col-md-3, "360 gal. Propane"), level in a progress bar's
 *       aria-valuenow, "Approximately N gallons in tank", "Reading
 *       Date: M/D/YYYY", "Last Delivery: M/D/YYYY", current price
 *       "$N.NNNN". The delivery order tracker (div.dst-track) sits in
 *       the sibling row after the tank row; its is-active step label is
 *       one of "No Order Yet", "Scheduling Delivery",
 *       "Delivery Scheduled", "Delivered", and a scheduled date may
 *       appear in div.dst-message.
 *
 *  A fresh login is done on every poll: at twice a day that is simpler
 *  and more robust than trying to keep a portal session alive in driver
 *  state. Cookies are carried manually between the requests of one poll
 *  and never stored or logged.
 *
 *  Polling: twice daily at 6:07 AM and 6:07 PM hub local time, so a
 *  tank monitor that reports once a day is picked up within ~12 hours
 *  and a single failed poll does not lose a whole day. Every successful
 *  poll force-sends events (isStateChange) for the key attributes even
 *  when values are unchanged, giving the event logger two history
 *  points per day. The reading date only has day resolution, so
 *  readingAgeDays is whole days between the reading date and today.
 *
 *  Credentials are entered by the user in the device preferences and are
 *  only ever sent to the portal over HTTPS. They are never logged, and
 *  neither are cookies or response bodies.
 *
 *  Ported from the Home Assistant integration
 *  connorgallopo/Superior-Plus-Propane-US-and-CA (api_us.py / api.py),
 *  MIT License, Copyright (c) 2025 Connor Gallopo. The browser-like
 *  request headers below are also from that integration: the portal
 *  sits behind bot filtering that expects a current desktop Chrome.
 *
 *  Change history:
 *    2026-12-17  Jeff Lupien  1.0.0  Initial release.
 *    2026-12-17  Jeff Lupien  1.0.1  Hubitat response header values can
 *      arrive as "name: value" strings (observed live: Location came back
 *      as "location: /", which built an invalid redirect URI). Strip a
 *      leading header-name prefix from Location/Set-Cookie values.
 *    2026-12-17  Jeff Lupien  1.0.2  Hubitat httpGet/httpPost follow
 *      redirects by default, which swallowed the login 302 (and its
 *      auth Set-Cookie) and looped GET / into ClientProtocolException.
 *      Pass followRedirects: false; this driver follows manually.
 *    2026-12-17  Jeff Lupien  1.0.3  Clear lastError to "none" on success
 *      (empty-string event left the stale error showing on device page).
 *    2026-12-17  Jeff Lupien  1.1.0  Add daysSinceDelivery attribute so
 *      Rule Machine low-tank alerts can test delivery recency numerically
 *      (RM cannot do date math on the lastDeliveryDate string).
 *    2026-12-17  Jeff Lupien  1.1.1  Add Sensor capability so the device
 *      appears in capability-based selectors (Activity Viewer sensors).
 */

import groovy.transform.Field

@Field static final String VERSION = "1.1.1"
@Field static final String ORIGIN = "https://mysuperioraccountlogin.com"
@Field static final String LOGIN_URL = "https://mysuperioraccountlogin.com/Account/Login?ReturnUrl=%2F"
@Field static final String HOME_URL = "https://mysuperioraccountlogin.com/"
@Field static final String CUSTOMERS_URL = "https://mysuperioraccountlogin.com/Customers"
@Field static final String TANK_URL = "https://mysuperioraccountlogin.com/Tank"
@Field static final Integer HTTP_TIMEOUT_SECONDS = 30
@Field static final Integer MAX_ATTEMPTS = 2
@Field static final String POLL_CRON = "0 7 6,18 * * ?"   // 6:07 AM + 6:07 PM daily

metadata {
    definition(
        name: "Superior Plus Propane",
        namespace: "jlupien",
        author: "Jeff Lupien",
        singleThreaded: true
    ) {
        capability "Sensor"      // marker only; puts device in sensor selectors
        capability "Initialize"  // initialize()
        capability "Refresh"     // refresh()

        attribute "level", "number"                 // percent full
        attribute "gallons", "number"               // approx. gallons in tank
        attribute "capacity", "number"              // tank capacity, gallons
        attribute "readingDate", "string"           // M/D/YYYY, day resolution only
        attribute "readingAgeDays", "number"        // whole days since readingDate
        attribute "pricePerGallon", "number"
        attribute "deliveryStatus", "string"        // portal tracker label
        attribute "lastDeliveryDate", "string"      // M/D/YYYY
        attribute "daysSinceDelivery", "number"     // whole days since lastDeliveryDate
        attribute "scheduledDeliveryDate", "string" // M/D/YYYY, "" when none scheduled
        attribute "tankId", "string"                // slug of the service address cell
        attribute "lastPoll", "string"              // last successful poll, hub time
        // awaiting credentials, ok, login failed, portal error
        attribute "connectionStatus", "string"
        attribute "lastError", "string"
    }

    preferences {
        input name: "emailAddress", type: "text", title: "Portal email address", required: true
        input name: "portalPassword", type: "password", title: "Portal password", required: true
        input name: "tankMatch", type: "text", title: "Tank match (optional substring of the tank ID/address; blank = first tank on the account)", required: false
        input name: "staleThresholdDays", type: "number", title: "Warn when the tank reading is older than this many days", defaultValue: 3, required: true
        input name: "debugLogging", type: "bool", title: "Enable debug logging", defaultValue: false
    }
}

// ========== Lifecycle ==========

def installed() {
    infoLog("installed: Superior Plus Propane ${VERSION} installed; enter portal credentials in Preferences")
    schedulePolls()
    setConnectionStatus("awaiting credentials")
}

def initialize() {
    debugLog("initialize: rescheduling twice-daily polls")
    schedulePolls()
}

def updated() {
    debugLog("updated: preferences saved")
    schedulePolls()
    if (hasCredentials()) {
        // Poll a few seconds from now rather than inside updated(), so
        // saving preferences does not block on the portal.
        runIn(3, "refresh")
    } else {
        setConnectionStatus("awaiting credentials")
        warnLog("updated: portal email/password not set - enter them in Preferences and save")
    }
}

private void schedulePolls() {
    unschedule()
    schedule(POLL_CRON, "scheduledPoll")
}

def scheduledPoll() {
    refresh()
}

private boolean hasCredentials() {
    return settings.emailAddress?.trim() && settings.portalPassword
}

// ========== Polling ==========

def refresh() {
    if (!hasCredentials()) {
        setConnectionStatus("awaiting credentials")
        warnLog("refresh: portal email/password not set - enter them in Preferences and save")
        return
    }
    if (state.polling && state.pollStartedAt && (now() - (state.pollStartedAt as Long)) < 600000L) {
        debugLog("refresh: a poll is already in progress, skipping")
        return
    }
    state.polling = true
    state.pollStartedAt = now()
    try {
        Map result = null
        String failureKind = null
        String failureMessage = null
        for (int attempt = 1; attempt <= MAX_ATTEMPTS && result == null; attempt++) {
            try {
                result = pollPortal()
            } catch (RuntimeException e) {
                String msg = e.message ?: "unknown failure"
                if (msg.startsWith("AUTH|")) {
                    // Wrong credentials will not fix themselves on a retry.
                    failureKind = "login failed"
                    failureMessage = msg.substring(5)
                    break
                }
                failureKind = "portal error"
                failureMessage = msg.startsWith("PORTAL|") ? msg.substring(7) : msg
                if (attempt < MAX_ATTEMPTS) {
                    debugLog("refresh: attempt ${attempt} failed (${failureMessage}), retrying")
                    pauseExecution(5000)
                }
            }
        }
        if (result != null) {
            publishTank(result)
        } else {
            setConnectionStatus(failureKind ?: "portal error")
            sendEvent(name: "lastError", value: failureMessage ?: "unknown failure", isStateChange: true)
            errorLog("refresh: ${failureKind}: ${failureMessage} (keeping last good values)")
        }
    } finally {
        state.polling = false
        state.pollStartedAt = null
    }
}

// One full portal read: login, settle, tank page, parse, pick a tank.
// Throws prefixed RuntimeExceptions (see authFailure/portalFailure)
// with credential-free messages.
private Map pollPortal() {
    Map<String, String> cookies = [:]
    login(cookies)
    String tankHtml = fetchTankPage(cookies)
    if (tankHtml == null) {
        // Session bounced back to the login page; log in once more.
        debugLog("pollPortal: tank page redirected to login, logging in again")
        cookies = [:]
        login(cookies)
        tankHtml = fetchTankPage(cookies)
        if (tankHtml == null) {
            throw portalFailure("tank page redirected to login right after a successful login")
        }
    }
    List<Map> tanks = parseTankPage(tankHtml)
    if (!tanks) {
        throw portalFailure("tank page contained no tank rows (portal layout may have changed, or the session did not settle)")
    }
    return pickTank(tanks)
}

private void login(Map<String, String> cookies) {
    Map page = httpRequest("GET", LOGIN_URL, cookies, null)
    if (page.status != 200) {
        throw portalFailure("login page returned HTTP ${page.status}")
    }
    String token = extractAntiforgeryToken(page.body as String)
    if (!token) {
        throw portalFailure("login page has no __RequestVerificationToken")
    }
    String form = [
        "__RequestVerificationToken=${urlEncode(token)}",
        "EmailAddress=${urlEncode(settings.emailAddress.trim())}",
        "Password=${urlEncode(settings.portalPassword)}",
        "RememberMe=true"
    ].join("&")
    Map resp = httpRequest("POST", LOGIN_URL, cookies, form)
    if (resp.status != 200) {
        throw portalFailure("login POST returned HTTP ${resp.status}")
    }
    if (looksLikeLoginPage(resp.body as String)) {
        throw authFailure("portal rejected the email or password")
    }
    // The tank page stays empty until the session has visited these.
    for (String url : [HOME_URL, CUSTOMERS_URL]) {
        Map settle = httpRequest("GET", url, cookies, null)
        if (settle.status != 200 || looksLikeLoginPage(settle.body as String)) {
            throw portalFailure("session-settling page ${url} returned HTTP ${settle.status} after login")
        }
    }
    debugLog("login: ok (${cookies.size()} cookies held for this poll)")
}

// Returns the tank page HTML, or null if the session expired.
private String fetchTankPage(Map<String, String> cookies) {
    Map resp = httpRequest("GET", TANK_URL, cookies, null)
    if (looksLikeLoginPage(resp.body as String)) {
        return null
    }
    if (resp.status != 200) {
        throw portalFailure("tank page returned HTTP ${resp.status}")
    }
    return resp.body as String
}

private boolean looksLikeLoginPage(String html) {
    if (!html) return false
    return html.contains('action="/Account/Login"') ||
           (html.contains('name="Password"') && html.contains('name="EmailAddress"'))
}

private String extractAntiforgeryToken(String html) {
    if (!html) return null
    def m = html =~ /(?is)<input[^>]*name="__RequestVerificationToken"[^>]*value="([^"]+)"/
    if (m.find()) return m.group(1)
    m = html =~ /(?is)<input[^>]*value="([^"]+)"[^>]*name="__RequestVerificationToken"/
    return m.find() ? m.group(1) : null
}

// ========== HTTP plumbing (manual cookie jar, manual redirects) ==========

// Returns [status: int, body: String]. Updates the cookie jar from any
// Set-Cookie headers. Follows redirects itself (POST 302 becomes GET)
// in case the hub HTTP client does not.
private Map httpRequest(String method, String url, Map<String, String> cookies, String formBody) {
    String currentMethod = method
    String currentUrl = url
    String currentBody = formBody
    for (int hop = 0; hop <= 5; hop++) {
        Map params = [
            uri: currentUrl,
            headers: browserHeaders(cookies, currentMethod == "POST"),
            timeout: HTTP_TIMEOUT_SECONDS,
            // Hubitat follows redirects by default; that would swallow
            // the login 302 and its auth Set-Cookie before we see them.
            followRedirects: false
        ]
        if (currentMethod == "POST") {
            params.contentType = "application/x-www-form-urlencoded"
            params.body = currentBody
        }
        Map resp = null
        try {
            if (currentMethod == "POST") {
                httpPost(params) { r -> resp = captureResponse(r) }
            } else {
                httpGet(params) { r -> resp = captureResponse(r) }
            }
        } catch (Exception e) {
            // Hubitat throws on non-2xx with the response attached.
            def r = null
            try { r = e.response } catch (Exception ignored) { }
            if (r == null) {
                throw portalFailure("${currentMethod} ${pathOf(currentUrl)} failed: ${e.class.simpleName}")
            }
            resp = captureResponse(r)
        }
        absorbCookies(cookies, resp.headers as Map)
        debugLog("httpRequest: ${currentMethod} ${pathOf(currentUrl)} -> HTTP ${resp.status}, cookies held: ${cookies.keySet().sort()}")
        String location = headerValue(resp.headers as Map, "Location")
        if (resp.status >= 300 && resp.status < 400 && location) {
            currentUrl = resolveUrl(currentUrl, location)
            if (resp.status != 307 && resp.status != 308) {
                currentMethod = "GET"
                currentBody = null
            }
            continue
        }
        return [status: resp.status, body: resp.body ?: ""]
    }
    throw portalFailure("too many redirects starting at ${pathOf(url)}")
}

private Map captureResponse(def r) {
    String body = ""
    try {
        body = r.data?.toString() ?: ""
    } catch (Exception ignored) {
        body = ""
    }
    return [status: (r.status ?: 0) as Integer, headers: (r.headers ?: [:]) as Map, body: body]
}

private Map browserHeaders(Map<String, String> cookies, boolean isPost) {
    Map headers = [
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language": "en-US,en;q=0.9,fr-CA;q=0.8",
        "Cache-Control": "no-cache",
        "Origin": ORIGIN,
        "Pragma": "no-cache",
        "Referer": LOGIN_URL,
        "Sec-Ch-Ua": '"Google Chrome";v="159", "Chromium";v="159", "Not_A Brand";v="24"',
        "Sec-Ch-Ua-Mobile": "?0",
        "Sec-Ch-Ua-Platform": '"Windows"',
        "Sec-Fetch-Dest": "document",
        "Sec-Fetch-Mode": "navigate",
        "Sec-Fetch-Site": "same-origin",
        "Sec-Fetch-User": "?1",
        "Upgrade-Insecure-Requests": "1",
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"
    ]
    if (cookies) {
        headers["Cookie"] = cookies.collect { k, v -> "${k}=${v}" }.join("; ")
    }
    return headers
}

private String headerValue(Map headers, String name) {
    if (!headers) return null
    for (Map.Entry e : headers.entrySet()) {
        if (e.key?.toString()?.equalsIgnoreCase(name)) {
            def v = e.value
            String s = (v instanceof List) ? (v ? v[0]?.toString() : null) : v?.toString()
            return stripHeaderName(name, s)
        }
    }
    return null
}

// Hubitat can hand back header values as "name: value" strings (the
// header object's toString) instead of the bare value. Observed live
// 2026-12-17: Location arrived as "location: /".
private String stripHeaderName(String name, String value) {
    if (value == null) return null
    String s = value.trim()
    String prefix = name.toLowerCase() + ":"
    if (s.toLowerCase().startsWith(prefix)) {
        s = s.substring(prefix.length()).trim()
    }
    return s
}

// Set-Cookie may arrive as a list, a single string, or several cookies
// comma-joined into one string (Expires dates contain commas, so split
// only where a new name= pair begins). Values are never logged.
private void absorbCookies(Map<String, String> jar, Map headers) {
    if (!headers) return
    List<String> raw = []
    for (Map.Entry e : headers.entrySet()) {
        if (e.key?.toString()?.equalsIgnoreCase("Set-Cookie")) {
            if (e.value instanceof List) {
                e.value.each { raw << it?.toString() }
            } else if (e.value != null) {
                raw << e.value.toString()
            }
        }
    }
    for (String header : raw) {
        if (!header) continue
        header = stripHeaderName("Set-Cookie", header)
        for (String piece : header.split(/,\s*(?=[^;,=\s]+?=)/)) {
            String pair = piece.split(";", 2)[0].trim()
            int eq = pair.indexOf("=")
            if (eq <= 0) continue
            String name = pair.substring(0, eq).trim()
            String value = pair.substring(eq + 1).trim()
            if (value) {
                jar[name] = value
            } else {
                jar.remove(name)
            }
        }
    }
}

private String resolveUrl(String base, String location) {
    location = location.trim()
    if (location.startsWith("http://") || location.startsWith("https://")) return location
    if (location.startsWith("//")) return "https:" + location
    if (location.startsWith("/")) return ORIGIN + location
    return ORIGIN + "/" + location
}

private String pathOf(String url) {
    // Path only, for logs: never log query strings.
    String u = url.replaceFirst(/^https?:\/\/[^\/]+/, "")
    int q = u.indexOf("?")
    return (q >= 0) ? u.substring(0, q) : u
}

private String urlEncode(String s) {
    StringBuilder out = new StringBuilder()
    for (byte b : s.getBytes("UTF-8")) {
        int c = b & 0xFF
        boolean unreserved = (c >= 65 && c <= 90) || (c >= 97 && c <= 122) ||
                             (c >= 48 && c <= 57) || c == 45 || c == 95 || c == 46 || c == 126
        if (unreserved) {
            out.append((char) c)
        } else if (c == 32) {
            out.append("+")
        } else {
            out.append("%").append("0123456789ABCDEF".charAt(c >> 4)).append("0123456789ABCDEF".charAt(c & 15))
        }
    }
    return out.toString()
}

// ========== Tank page parsing ==========

// Each tank entry is a div.tank-row with an address cell; the delivery
// tracker lives in the following sibling row (which also carries the
// tank-row class in the portal markup), so a tank's search region runs
// from its row up to the next tank row that has an address cell.
private List<Map> parseTankPage(String html) {
    List<Integer> starts = []
    def m = html =~ /(?is)<div[^>]*class="[^"]*\btank-row\b[^"]*"[^>]*>/
    while (m.find()) {
        starts << m.start()
    }
    List<String> segments = []
    for (int i = 0; i < starts.size(); i++) {
        int from = starts[i]
        int to = (i + 1 < starts.size()) ? starts[i + 1] : html.length()
        segments << html.substring(from, to)
    }
    List<Map> tanks = []
    for (int i = 0; i < segments.size(); i++) {
        if (!segments[i].contains("col-md-2")) continue
        String region = segments[i]
        for (int j = i + 1; j < segments.size() && !segments[j].contains("col-md-2"); j++) {
            region += segments[j]
        }
        Map tank = parseTankSegment(segments[i], region)
        if (tank != null) tanks << tank
    }
    return tanks
}

private Map parseTankSegment(String segment, String region) {
    String address = null
    def am = segment =~ /(?is)col-md-2[^>]*>(.*?)<\/div>/
    if (am.find()) {
        String firstLine = am.group(1).split(/(?i)<br[^>]*>/)[0]
        address = collapseWhitespace(stripTags(firstLine))
    }
    if (!address) return null

    String text = collapseWhitespace(stripTags(segment))

    BigDecimal level = null
    def lm = segment =~ /(?is)aria-valuenow="([\d.]+)"/
    if (lm.find()) level = parseNumber(lm.group(1))

    BigDecimal capacity = firstNumber(text, /([\d,]+(?:\.\d+)?)\s*gal\./)
    BigDecimal gallons = firstNumber(text, /Approximately\s+([\d,]+(?:\.\d+)?)\s+gallons/)
    BigDecimal price = firstNumber(text, /\$\s*([\d,]+\.\d+)/)
    String readingDate = labelledDate(text, "Reading Date:")
    String lastDelivery = labelledDate(text, "Last Delivery:")

    Map delivery = parseDeliveryTracker(region)

    return [
        tankId: slugify(address),
        address: address,
        level: level,
        gallons: gallons,
        capacity: capacity,
        pricePerGallon: price,
        readingDate: readingDate,
        lastDeliveryDate: lastDelivery,
        deliveryStatus: delivery.status,
        scheduledDeliveryDate: delivery.scheduledDate
    ]
}

// The tracker's current step carries is-active; take the last active
// label in case earlier steps keep the class.
private Map parseDeliveryTracker(String region) {
    List<String> labels = []
    def m = region =~ /(?is)dst-step[^"]*is-active.*?dst-label[^>]*>([^<]+)</
    while (m.find()) {
        labels << collapseWhitespace(decodeEntities(m.group(1)))
    }
    if (!labels) return [status: null, scheduledDate: null]
    String label = labels[-1]
    Map<String, String> known = [
        "no order yet": "No Order Yet",
        "scheduling delivery": "Scheduling Delivery",
        "delivery scheduled": "Delivery Scheduled",
        "delivered": "Delivered"
    ]
    String status = known[label.toLowerCase()]
    if (status == null) {
        debugLog("parseDeliveryTracker: unrecognized delivery step '${label}'")
        return [status: null, scheduledDate: null]
    }
    String scheduledDate = null
    if (status == "Delivery Scheduled") {
        def mm = region =~ /(?is)dst-message[^>]*>(.*?)<\/div>/
        if (mm.find()) {
            String msgText = collapseWhitespace(stripTags(mm.group(1)))
            def dm = msgText =~ /(\d{1,2}\/\d{1,2}\/\d{4})/
            if (dm.find()) scheduledDate = dm.group(1)
        }
    }
    return [status: status, scheduledDate: scheduledDate]
}

private Map pickTank(List<Map> tanks) {
    String match = settings.tankMatch?.trim()?.toLowerCase()
    if (match) {
        Map found = tanks.find {
            it.tankId?.contains(match) || it.address?.toLowerCase()?.contains(match)
        }
        if (found) return found
        warnLog("pickTank: no tank matched the Tank match preference; using the first of ${tanks.size()} tank(s)")
    } else if (tanks.size() > 1) {
        warnLog("pickTank: account has ${tanks.size()} tank entries; using the first (set the Tank match preference to choose another)")
    }
    return tanks[0]
}

private BigDecimal firstNumber(String text, String regex) {
    def m = text =~ regex
    return m.find() ? parseNumber(m.group(1)) : null
}

private BigDecimal parseNumber(String s) {
    if (s == null) return null
    try {
        return new BigDecimal(s.replace(",", "").trim())
    } catch (Exception ignored) {
        return null
    }
}

private String labelledDate(String text, String label) {
    def m = text =~ /${label}\s*(\d{1,2}\/\d{1,2}\/\d{4})/
    return m.find() ? m.group(1) : null
}

private String stripTags(String html) {
    if (!html) return ""
    String s = html.replaceAll(/(?i)<br[^>]*>/, " ")
    s = s.replaceAll(/<[^>]+>/, " ")
    return decodeEntities(s)
}

private String decodeEntities(String s) {
    if (!s) return ""
    return s.replace("&nbsp;", " ")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&quot;", '"')
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
}

private String collapseWhitespace(String s) {
    return s ? s.replaceAll(/\s+/, " ").trim() : ""
}

private String slugify(String s) {
    return s.toLowerCase().replaceAll(/[^a-z0-9]+/, "-").replaceAll(/^-+|-+$/, "")
}

// ========== Publishing ==========

private void publishTank(Map tank) {
    if (tank.level == null && tank.gallons == null) {
        setConnectionStatus("portal error")
        sendEvent(name: "lastError", value: "tank row parsed but level and gallons were both missing", isStateChange: true)
        errorLog("publishTank: tank row had neither level nor gallons; keeping last good values")
        return
    }
    if (tank.level != null && (tank.level < 0 || tank.level > 100)) {
        warnLog("publishTank: level ${tank.level}% is outside 0-100; publishing as reported")
    }

    // Force every event so the event logger gets a history point on
    // every poll, even when nothing changed. Fields the portal did not
    // provide this time keep their last good values.
    forceEvent("tankId", tank.tankId)
    forceEvent("level", asNumber(tank.level))
    forceEvent("gallons", asNumber(tank.gallons))
    forceEvent("capacity", asNumber(tank.capacity))
    forceEvent("pricePerGallon", tank.pricePerGallon)
    forceEvent("readingDate", tank.readingDate)
    forceEvent("lastDeliveryDate", tank.lastDeliveryDate)
    if (tank.deliveryStatus != null) {
        forceEvent("deliveryStatus", tank.deliveryStatus)
        forceEvent("scheduledDeliveryDate", tank.scheduledDeliveryDate ?: "")
    }

    Integer ageDays = readingAgeDays(tank.readingDate as String)
    forceEvent("readingAgeDays", ageDays)
    forceEvent("daysSinceDelivery", readingAgeDays(tank.lastDeliveryDate as String))

    sendEvent(name: "lastPoll", value: new Date().format("yyyy-MM-dd HH:mm:ss"), isStateChange: true)
    sendEvent(name: "lastError", value: "none", isStateChange: true)
    setConnectionStatus("ok")

    infoLog("refresh: level ${tank.level}% (${tank.gallons} gal of ${tank.capacity}), " +
            "reading ${tank.readingDate} (${ageDays} day(s) old), " +
            "price \$${tank.pricePerGallon}/gal, delivery: ${tank.deliveryStatus ?: 'unknown'}")

    int threshold = (settings.staleThresholdDays ?: 3) as int
    if (ageDays != null && ageDays > threshold) {
        warnLog("refresh: tank reading is ${ageDays} days old (reading date ${tank.readingDate}), " +
                "older than the ${threshold}-day stale threshold - the tank monitor may have stopped reporting")
    }
}

private void forceEvent(String name, def value) {
    if (value == null) return
    sendEvent(name: name, value: value, isStateChange: true)
}

// Whole numbers publish as integers (59, not 59.0); price keeps its
// decimals because it never goes through here.
private def asNumber(BigDecimal v) {
    if (v == null) return null
    return (v.stripTrailingZeros().scale() <= 0) ? v.intValue() : v
}

private Integer readingAgeDays(String readingDate) {
    if (!readingDate) return null
    try {
        Date reading = Date.parse("M/d/yyyy", readingDate)
        Date today = Date.parse("yyyy-MM-dd", new Date().format("yyyy-MM-dd"))
        long diffMs = today.time - reading.time
        long days = Math.round(diffMs / 86400000.0d)
        return (days < 0) ? 0 : (days as Integer)
    } catch (Exception e) {
        warnLog("readingAgeDays: could not parse reading date '${readingDate}'")
        return null
    }
}

private void setConnectionStatus(String value) {
    sendEvent(name: "connectionStatus", value: value, isStateChange: true)
}

// ========== Logging (never credentials, cookies, or bodies) ==========

private void debugLog(String msg) {
    if (settings.debugLogging) log.debug(msg)
}

private void infoLog(String msg) {
    log.info(msg)
}

private void warnLog(String msg) {
    log.warn(msg)
}

private void errorLog(String msg) {
    log.error(msg)
}

// ========== Failure types ==========
// Prefixed RuntimeExceptions instead of custom exception classes, which
// the Hubitat sandbox is not guaranteed to accept in a driver script.

private RuntimeException authFailure(String message) {
    return new RuntimeException("AUTH|" + message)
}

private RuntimeException portalFailure(String message) {
    return new RuntimeException("PORTAL|" + message)
}
