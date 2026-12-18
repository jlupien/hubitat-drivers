/**
 *  Cync Light Child Driver for Hubitat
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
 *  Child RGBW device for one GE Cync Wi-Fi light, created and fed by
 *  the Cync parent driver. This driver holds no credentials and makes
 *  no network calls itself; commands delegate to the parent, which
 *  owns the Cync cloud login and TLS socket, and state arrives via
 *  applyState() calls from the parent (status pages and pushed
 *  SYNC/PIPE_SYNC updates).
 *
 *  Conversions:
 *  - Brightness is 0-100 on both sides (Hubitat level, Cync
 *    brightness), so level maps 1:1. Level 0 is sent as power off.
 *  - Color temperature: Cync uses a 1-100 scale where 1 is the most
 *    orange/warm and 100 the most blue/cool (verified live
 *    2026-12-15: cool white set in the Cync app reported byte ~99;
 *    Home Assistant maps it this way, OpenCync's docstring is
 *    backwards). It is mapped linearly onto 2000K..7000K (the
 *    Dynamic Effects Neon strip's rated range). This is an
 *    approximation; the strip's actual output at a given Kelvin
 *    value has not been measured.
 *  - Hubitat hue/saturation are 0-100; Cync takes raw RGB 0-255.
 *    Conversions happen here so the parent only speaks Cync units.
 *  - The device reports a color-mode byte: 1-100 means color
 *    temperature mode (the value is the Cync temp scale), 254 means
 *    RGB mode. applyState only updates the attributes for the active
 *    mode, so switching modes does not clobber the other mode's
 *    last-known values.
 *
 *  State policy: confirmed state wins. When the parent accepts a
 *  command packet onto the socket, the child updates optimistically
 *  so dashboards/rules react immediately; the parent then queries
 *  status and any pushed update overwrites the optimistic values
 *  with what the device actually reports. When the parent refuses a
 *  command (e.g. socket down), nothing changes here.
 *
 *  Change history:
 *    2026-12-14  Jeff Lupien  1.0.0  Initial release.
 *    2026-12-14  Jeff Lupien  1.1.0  Code-review fixes: RGB state
 *                                     only on color-mode byte 254;
 *                                     level/color commands route
 *                                     through combo preserving
 *                                     unspecified attributes;
 *                                     level 0 in setColor/setCT is
 *                                     off(); setOnline availability
 *                                     from parent; refresh kicks
 *                                     parent reconnect; single
 *                                     hue/saturation optimistic
 *                                     emission. Kelvin mapping
 *                                     unchanged pending live
 *                                     verification (review B1).
 *    2026-12-15  Jeff Lupien  1.2.0  Version bump with parent gate removal.
 *    2026-12-15  Jeff Lupien  1.2.1  Kelvin mapping flipped: Cync 1 =
 *                                     warm, 100 = cool (verified live).
 */

import groovy.transform.Field

@Field static final String VERSION = "1.2.2"
// Kelvin endpoints for the Cync 1-100 color-temp scale.
@Field static final Integer KELVIN_COOL = 7000  // Cync 100, most blue
@Field static final Integer KELVIN_WARM = 2000  // Cync 1, most orange

metadata {
    definition(
        name: "Cync Light",
        namespace: "jlupien",
        author: "Jeff Lupien",
        importUrl: "https://raw.githubusercontent.com/jlupien/hubitat-drivers/master/cync/drivers/cync-light.groovy",
        singleThreaded: true
    ) {
        capability "Switch"            // on(), off(), switch
        capability "SwitchLevel"       // setLevel(), level
        capability "ColorControl"      // setColor(), setHue(), setSaturation(), hue, saturation, colorMode, RGB
        capability "ColorTemperature"  // setColorTemperature(), colorTemperature
        capability "Refresh"           // refresh()
        capability "Initialize"        // initialize()

        attribute "red", "number"
        attribute "green", "number"
        attribute "blue", "number"
        attribute "online", "string"          // online, offline, unknown
        attribute "cyncDeviceKey", "string"   // parent-side identity, homeId-meshDeviceId
        attribute "deviceTypeId", "number"
        attribute "lastUpdate", "string"
    }

    preferences {
        input name: "enableDebugLogging", type: "bool", title: "Enable Debug Logging", defaultValue: false
        input name: "enableInfoLogging", type: "bool", title: "Enable Description Text (Info) Logging", defaultValue: true
        input name: "enableWarnLogging", type: "bool", title: "Enable Warning Logging", defaultValue: true
        input name: "enableErrorLogging", type: "bool", title: "Enable Error Logging", defaultValue: true
    }
}

def installed() {
    debugLog("installed: Cync Light ${VERSION} installed")
    initialize()
}

def initialize() {
    debugLog("initialize: complete (state arrives from parent)")
}

def updated() {
    debugLog("updated: settings applied")
    if (settings.enableDebugLogging) {
        runIn(1800, "disableDebugLogging", [overwrite: true])
    }
}

def disableDebugLogging() {
    if (settings.enableDebugLogging) {
        device.updateSetting("enableDebugLogging", [value: "false", type: "bool"])
        infoLog("Debug logging disabled after 30 minutes")
    }
}

/**
 * Called by the parent at discovery time with this device's identity.
 * The key is how commands find their way back to the parent's device
 * record; it is also surfaced as an attribute for debugging.
 */
def setDeviceInfo(Map info) {
    state.deviceKey = info.key
    sendEvent(name: "cyncDeviceKey", value: info.key)
    if (info.typeId != null) {
        sendEvent(name: "deviceTypeId", value: info.typeId)
    }
    if (info.online != null) {
        sendEvent(name: "online", value: info.online ? "online" : "offline")
    }
}

/**
 * B11: availability from the parent (online/offline/unknown).
 * Unknown means the parent cannot currently see the device; the
 * switch attribute is deliberately left at its last confirmed
 * value rather than faked off.
 */
def setOnline(String value) {
    if (value in ["online", "offline", "unknown"]) {
        sendEvent(name: "online", value: value)
    }
}

// ========== State from parent ==========

/**
 * Apply confirmed device state. Map keys: isOn (bool), brightness
 * (0-100 or null), colorModeByte (1-100 = CT scale, 254 = RGB, or
 * null), rgb ([r,g,b] or null), online (bool or null).
 */
def applyState(Map s) {
    if (s.isOn != null) {
        sendEvent(name: "switch", value: s.isOn ? "on" : "off",
                  descriptionText: "${device.displayName} is ${s.isOn ? 'on' : 'off'}")
    }
    if (s.brightness != null) {
        int level = clampInt(s.brightness as int, 0, 100)
        // Hubitat level 0 reads as "off" to most apps. A light that
        // reports on with brightness 0 keeps level 1; a light that
        // is off keeps its last non-zero level for the next on().
        if (level > 0) {
            sendEvent(name: "level", value: level, unit: "%")
        } else if (s.isOn) {
            sendEvent(name: "level", value: 1, unit: "%")
        }
    }
    Integer modeByte = (s.colorModeByte != null) ? (s.colorModeByte as int) : null
    if (modeByte != null && modeByte >= 1 && modeByte <= 100) {
        sendEvent(name: "colorMode", value: "CT")
        sendEvent(name: "colorTemperature", value: cyncTempToKelvin(modeByte), unit: "K")
    } else if (modeByte != null && modeByte == 254 && s.rgb != null) {
        // B12: 254 is the RGB marker (HA). Other non-CT bytes are
        // effect/light-show modes; claiming their RGB bytes as the
        // color would corrupt hue/saturation/RGB attributes, so
        // they touch no color attributes at all.
        sendEvent(name: "colorMode", value: "RGB")
        applyRgbAttributes(s.rgb as List)
    }
    if (s.online != null) {
        sendEvent(name: "online", value: s.online ? "online" : "offline")
    }
    // Throttled: parent pushes state every ~30s, which made lastUpdate
    // ~2,900 events/day of pure bookkeeping (2026-12-18 event-log audit).
    if (now() - (state.lastUpdateEventMs ?: 0) >= 5 * 60 * 1000) {
        state.lastUpdateEventMs = now()
        sendEvent(name: "lastUpdate", value: new Date().format("yyyy-MM-dd HH:mm:ss"))
    }
    debugLog("applyState: ${s}")
}

private def applyRgbAttributes(List rgb, boolean emitHueSaturation = true) {
    int r = clampInt(rgb[0] as int, 0, 255)
    int g = clampInt(rgb[1] as int, 0, 255)
    int b = clampInt(rgb[2] as int, 0, 255)
    sendEvent(name: "red", value: r)
    sendEvent(name: "green", value: g)
    sendEvent(name: "blue", value: b)
    sendEvent(name: "RGB", value: String.format("#%02X%02X%02X", r, g, b))
    if (emitHueSaturation) {
        List hsv = rgbToHsv(r, g, b)
        sendEvent(name: "hue", value: hsv[0])
        sendEvent(name: "saturation", value: hsv[1])
    }
}

/** Current level if known and usable, else null. */
private Integer currentLevel() {
    def lvl = device.currentValue("level")
    if (lvl == null) {
        return null
    }
    int v = clampInt((lvl as Number).intValue(), 0, 100)
    return (v > 0) ? v : null
}

/**
 * B13: combo command preserving the color attributes the caller
 * did not specify, at the given level. Combo carries isOn=true,
 * so attribute commands reliably turn the light on (HA behavior)
 * instead of assuming a brightness/color packet does.
 */
private Map comboPreservingColor(int level) {
    Map cmd = [type: "combo", isOn: true, level: level]
    String mode = device.currentValue("colorMode")
    if (mode == "CT" && device.currentValue("colorTemperature") != null) {
        cmd.cyncTemp = kelvinToCyncTemp(clampInt(
            (device.currentValue("colorTemperature") as Number).intValue(),
            KELVIN_WARM, KELVIN_COOL))
    } else if (mode == "RGB" && device.currentValue("red") != null &&
               device.currentValue("green") != null && device.currentValue("blue") != null) {
        cmd.rgb = [(device.currentValue("red") as Number).intValue(),
                   (device.currentValue("green") as Number).intValue(),
                   (device.currentValue("blue") as Number).intValue()]
    }
    // Unknown color: combo color-mode 0xff leaves color alone.
    return cmd
}

// ========== Commands (delegate to parent) ==========

private boolean sendToParent(Map cmd) {
    if (!state.deviceKey) {
        warnLog("sendToParent: no device key yet (discovery has not run); command dropped")
        return false
    }
    if (parent == null) {
        warnLog("sendToParent: no parent device; command dropped")
        return false
    }
    return parent.sendLightCommand(state.deviceKey as String, cmd)
}

def on() {
    if (sendToParent([type: "power", isOn: true])) {
        sendEvent(name: "switch", value: "on", descriptionText: "${device.displayName} is on")
    }
}

def off() {
    if (sendToParent([type: "power", isOn: false])) {
        sendEvent(name: "switch", value: "off", descriptionText: "${device.displayName} is off")
    }
}

def setLevel(BigDecimal level) {
    setLevel(level, null)
}

def setLevel(BigDecimal level, BigDecimal duration) {
    // Cync has no fade-duration parameter in this protocol; duration
    // is accepted for capability compliance and ignored.
    int lvl = clampInt(Math.round(level.doubleValue()) as int, 0, 100)
    if (lvl == 0) {
        off()
        return
    }
    if (sendToParent(comboPreservingColor(lvl))) {
        sendEvent(name: "level", value: lvl, unit: "%")
        sendEvent(name: "switch", value: "on", descriptionText: "${device.displayName} is on")
    }
}

def setColorTemperature(BigDecimal kelvin) {
    setColorTemperature(kelvin, null, null)
}

def setColorTemperature(BigDecimal kelvin, BigDecimal level) {
    setColorTemperature(kelvin, level, null)
}

def setColorTemperature(BigDecimal kelvin, BigDecimal level, BigDecimal duration) {
    if (level != null && level.doubleValue() <= 0.0d) {
        off()  // B14: level 0 means off, never on at 1%.
        return
    }
    int k = clampInt(Math.round(kelvin.doubleValue()) as int, KELVIN_WARM, KELVIN_COOL)
    int cyncTemp = kelvinToCyncTemp(k)
    boolean sent
    Integer lvl = (level != null) ?
        clampInt(Math.round(level.doubleValue()) as int, 1, 100) : currentLevel()
    if (lvl != null) {
        sent = sendToParent([type: "combo", isOn: true, level: lvl, cyncTemp: cyncTemp])
        if (sent && level != null) {
            sendEvent(name: "level", value: lvl, unit: "%")
        }
    } else {
        // Level unknown: color packet + explicit power packet as
        // one unit, rather than inventing brightness 100.
        sent = sendToParent([type: "colorTemp", cyncTemp: cyncTemp, alsoPower: true])
    }
    if (sent) {
        sendEvent(name: "colorMode", value: "CT")
        sendEvent(name: "colorTemperature", value: k, unit: "K")
        sendEvent(name: "switch", value: "on", descriptionText: "${device.displayName} is on")
    }
}

def setColor(Map colorMap) {
    if (colorMap == null) {
        return
    }
    def currentHue = device.currentValue("hue")
    def currentSaturation = device.currentValue("saturation")
    int hue = (colorMap.hue != null) ? clampInt(Math.round((colorMap.hue as Number).doubleValue()) as int, 0, 100)
                                      : ((currentHue != null ? currentHue : 0) as int)
    int saturation = (colorMap.saturation != null) ? clampInt(Math.round((colorMap.saturation as Number).doubleValue()) as int, 0, 100)
                                                    : ((currentSaturation != null ? currentSaturation : 100) as int)
    if (colorMap.level != null && (colorMap.level as Number).doubleValue() <= 0.0d) {
        off()  // B14
        return
    }
    Integer level = (colorMap.level != null) ? clampInt(Math.round((colorMap.level as Number).doubleValue()) as int, 1, 100)
                                              : null
    List rgb = hsvToRgb(hue, saturation, 100)
    boolean sent
    Integer effectiveLevel = (level != null) ? level : currentLevel()
    if (effectiveLevel != null) {
        sent = sendToParent([type: "combo", isOn: true, level: effectiveLevel, rgb: rgb])
    } else {
        sent = sendToParent([type: "rgb", r: rgb[0], g: rgb[1], b: rgb[2], alsoPower: true])
    }
    if (sent) {
        sendEvent(name: "colorMode", value: "RGB")
        // B24: exact requested hue/saturation once; RGB attributes
        // without re-deriving (and re-emitting) hue/saturation.
        sendEvent(name: "hue", value: hue)
        sendEvent(name: "saturation", value: saturation)
        applyRgbAttributes(rgb, false)
        if (level != null) {
            sendEvent(name: "level", value: level, unit: "%")
        }
        sendEvent(name: "switch", value: "on", descriptionText: "${device.displayName} is on")
    }
}

def setHue(BigDecimal hue) {
    setColor([hue: hue, saturation: device.currentValue("saturation") != null ? device.currentValue("saturation") : 100])
}

def setSaturation(BigDecimal saturation) {
    setColor([hue: device.currentValue("hue") != null ? device.currentValue("hue") : 0, saturation: saturation])
}

def refresh() {
    // Status query via parent.
    // B23: when the socket is down, parent.childRefresh() kicks a
    // reconnect instead of the query silently going nowhere.
    if (parent != null) {
        try {
            parent.childRefresh()
        } catch (Exception ignored) {
            parent.queryStatus()
        }
    }
}

// ========== Conversions ==========

private int kelvinToCyncTemp(int kelvin) {
    // 2000K -> 1 (most orange), 7000K -> 100 (most blue), linear.
    double frac = (kelvin - KELVIN_WARM) / (double) (KELVIN_COOL - KELVIN_WARM)
    return clampInt(1 + (int) Math.round(frac * 99.0d), 1, 100)
}

private int cyncTempToKelvin(int cyncTemp) {
    double frac = (clampInt(cyncTemp, 1, 100) - 1) / 99.0d
    return (int) Math.round(KELVIN_WARM + frac * (KELVIN_COOL - KELVIN_WARM))
}

/** RGB 0-255 -> [hue 0-100, saturation 0-100, value 0-100]. */
private List rgbToHsv(int r, int g, int b) {
    double rd = r / 255.0d
    double gd = g / 255.0d
    double bd = b / 255.0d
    double max = Math.max(rd, Math.max(gd, bd))
    double min = Math.min(rd, Math.min(gd, bd))
    double delta = max - min
    double hue = 0.0d
    if (delta > 0.0d) {
        if (max == rd) {
            hue = 60.0d * (((gd - bd) / delta) % 6.0d)
        } else if (max == gd) {
            hue = 60.0d * (((bd - rd) / delta) + 2.0d)
        } else {
            hue = 60.0d * (((rd - gd) / delta) + 4.0d)
        }
    }
    if (hue < 0.0d) {
        hue += 360.0d
    }
    double saturation = (max == 0.0d) ? 0.0d : (delta / max)
    return [(int) Math.round(hue / 360.0d * 100.0d),
            (int) Math.round(saturation * 100.0d),
            (int) Math.round(max * 100.0d)]
}

/** Hubitat hue/saturation/value 0-100 -> [r, g, b] 0-255. */
private List hsvToRgb(int hue, int saturation, int value) {
    double h = (hue / 100.0d) * 360.0d
    double s = saturation / 100.0d
    double v = value / 100.0d
    double c = v * s
    double x = c * (1.0d - Math.abs(((h / 60.0d) % 2.0d) - 1.0d))
    double m = v - c
    double rd, gd, bd
    if (h < 60.0d)       { rd = c;   gd = x;   bd = 0.0d }
    else if (h < 120.0d) { rd = x;   gd = c;   bd = 0.0d }
    else if (h < 180.0d) { rd = 0.0d; gd = c;  bd = x }
    else if (h < 240.0d) { rd = 0.0d; gd = x;  bd = c }
    else if (h < 300.0d) { rd = x;   gd = 0.0d; bd = c }
    else                 { rd = c;   gd = 0.0d; bd = x }
    return [(int) Math.round((rd + m) * 255.0d),
            (int) Math.round((gd + m) * 255.0d),
            (int) Math.round((bd + m) * 255.0d)]
}

private int clampInt(int value, int low, int high) {
    return Math.max(low, Math.min(high, value))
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
