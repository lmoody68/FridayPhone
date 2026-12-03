package com.macvision.fridayphone

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * "Hey Friday, diagnose my car" — true zero-tap OBD-II diagnostic.
 *
 * Les plugs the Veepeak OBDCheck BLE+ into the port and says the phrase; Friday finds the adapter over BLE
 * ([ObdBle]), reads the car READ-ONLY (live PIDs + trouble codes + VIN), speaks the full readings aloud the
 * way the A.C.E. app does, and emails the report (with the VIN) to Les. No tap, no app to open.
 *
 * The ELM327 conversation, PID decoders, DTC knowledge base and verdict logic are ported verbatim from the
 * A.C.E. Mobile web app (ace.mac-vision.com) that was validated on Les's 2017 Audi Q7, so Friday's spoken
 * diagnosis matches the app exactly. TPMS/tire-pressure is NOT read — it isn't a standard OBD-II PID.
 */
object CarDiagnostic {
    private const val TAG = ListenerService.TAG
    private const val PREFS = "ace"
    private const val KEY_VIN = "last_vin"

    @Volatile private var busy = false
    // Confirm-gate for the ONE write (clearing codes): "clear the codes" arms it, "Friday yes" within the
    // window fires it. A write to the car must never happen without Les's explicit confirmation.
    @Volatile private var awaitingClear = false
    @Volatile private var clearDeadline = 0L

    /** Returns a spoken reply if this was a car command (diagnose / clear codes / readiness), else null. */
    fun handle(ctx: Context, text: String): String? {
        val t = text.lowercase()

        // 1) pending clear-codes confirmation window
        if (awaitingClear && System.currentTimeMillis() <= clearDeadline) {
            if (Regex("\\b(yes|yeah|yep|yup|confirm|do it)\\b").containsMatchIn(t)) {
                awaitingClear = false
                if (busy) return "One moment, sir — I'm still on the car."
                busy = true
                Thread { try { runClear(ctx.applicationContext) } finally { busy = false } }.start()
                return "Clearing the codes now, sir."
            }
            if (Regex("\\b(no|cancel|never ?mind|stop|leave it)\\b").containsMatchIn(t)) {
                awaitingClear = false
                return "Okay, sir — I'll leave the codes as they are."
            }
        } else if (awaitingClear) {
            awaitingClear = false                           // window expired
        }

        // Car commands are short + direct ("Friday clear the codes" / "diagnose my car"). A long
        // descriptive sentence ("Friday is trying to clear the codes on my car") is Les talking ABOUT
        // the car, not a command — ignore it so dictation can't misfire the clear/diagnose/readiness.
        if (t.trim().split(Regex("\\s+")).size > 8) return null

        val carWord = t.contains("car") || t.contains("vehicle") || t.contains("engine")

        // 2) clear codes / turn off the check engine light (arms the confirm gate)
        if ((t.contains("clear") && (t.contains("code") || carWord)) ||
            ((t.contains("turn off") || t.contains("cut off") || t.contains("reset")) &&
                (t.contains("check engine") || t.contains("engine light") || (t.contains("light") && carWord)))) {
            awaitingClear = true
            clearDeadline = System.currentTimeMillis() + 15000L
            return "That will clear the codes and turn the light off — but it won't fix the cause, and it resets " +
                "your emissions readiness. Say Friday yes to clear, or Friday no to leave it."
        }

        // 3) "is my car ready for inspection?" — read the emissions readiness monitors
        if ((t.contains("ready") && (t.contains("inspection") || t.contains("smog") || t.contains("emission") || carWord)) ||
            (t.contains("pass") && t.contains("inspection"))) {
            if (busy) return "I'm still reading your car, sir — one moment."
            busy = true
            Thread { try { runReadiness(ctx.applicationContext) } finally { busy = false } }.start()
            return "Checking your readiness monitors now, sir. Give me a moment to connect."
        }

        // 4) diagnose / scan / check my car
        val diagnose = t.contains("diagnos") ||
            ((t.contains("scan") || t.contains("check") || t.contains("read") || t.contains("test")) && carWord) ||
            (t.contains("run") && t.contains("diagnostic"))
        if (!diagnose) return null
        if (busy) return "I'm still reading your car, sir — one moment."
        busy = true
        Thread { try { runDiagnostic(ctx.applicationContext) } finally { busy = false } }.start()
        return "Reading your car now, sir. Give me a moment to connect."
    }

    // ── the full read, on a worker thread ───────────────────────────────────────
    private fun runDiagnostic(ctx: Context) {
        val obd = ObdBle(ctx)
        try {
            try {
                obd.connect()
            } catch (e: ObdBle.ObdException) {
                speak(connectError(e.code)); return
            }
            obd.send("ATSP0"); obd.send("0100", 8000)           // wake the protocol

            val live = HashMap<String, Double>()
            pid(obd, "010C") { (it[0] * 256 + it[1]) / 4.0 }?.let { live["RPM"] = it }
            pid(obd, "010D") { it[0].toDouble() }?.let { live["SPEED"] = it }                 // km/h
            pid(obd, "0105") { it[0] - 40.0 }?.let { live["COOLANT"] = it }                   // °C
            pid(obd, "0104") { (it[0] / 2.55).roundToInt().toDouble() }?.let { live["LOAD"] = it }
            pid(obd, "0111") { (it[0] / 2.55).roundToInt().toDouble() }?.let { live["THROTTLE"] = it }
            pid(obd, "0142") { ((it[0] * 256 + it[1]) / 1000.0 * 10).roundToInt() / 10.0 }?.let { live["VOLT"] = it }
            pid(obd, "012F") { (it[0] / 2.55).roundToInt().toDouble() }?.let { live["FUEL"] = it }
            pid(obd, "0107") { ((it[0] - 128) * 100.0 / 128).roundToInt().toDouble() }?.let { live["LTFT"] = it }

            var vin = readVin(obd)
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (vin != null) sp.edit().putString(KEY_VIN, vin).apply()        // remember the VIN for next time
            else vin = sp.getString(KEY_VIN, null)                            // fall back to the saved VIN

            val codes = readDtcs(obd)
            obd.close()

            if (live.isEmpty() && codes.isEmpty()) {
                speak("I reached the adapter, sir, but the car didn't answer. Make sure the ignition is on, then try again.")
                return
            }

            val verdict = verdict(live, codes)
            speak(narrate(live, codes, verdict))
            emailReport(vin, live, codes, verdict)
        } catch (e: Exception) {
            Log.w(TAG, "car diagnostic error: ${e.message}")
            speak("Something went wrong reading your car, sir. Let's try that again in a moment.")
        } finally {
            obd.close()
        }
    }

    private fun connectError(code: String): String = when (code) {
        "bt-off" -> "Your Bluetooth is off, sir. Turn it on and say, hey Friday diagnose my car."
        "perm" -> "I need Bluetooth permission, sir. Open the Friday app once and allow it, then try again."
        "not-found", "no-scan" -> "I couldn't find your car's adapter, sir. Make sure the scanner is plugged in and the ignition is on."
        "no-bt" -> "This phone has no Bluetooth available, sir."
        else -> "I couldn't connect to your car's adapter, sir. Check that it's plugged in and the ignition is on, then try again."
    }

    // ── clear codes (the ONE gated write — Mode 04) ─────────────────────────────
    private fun runClear(ctx: Context) {
        val obd = ObdBle(ctx)
        try {
            try { obd.connect() } catch (e: ObdBle.ObdException) { speak(connectError(e.code)); return }
            obd.send("ATSP0"); obd.send("0100", 8000)
            obd.send("04", 6000)                               // Mode 04: clear DTCs + turn the MIL off
            Thread.sleep(1500)                                 // let the ECU settle before re-reading
            val remaining = readDtcs(obd)
            obd.close()
            if (remaining.isEmpty()) {
                speak("Done, sir — codes cleared and the check engine light is off. Now drive it normally for a " +
                    "day or two and ask me to check it again. If the misfire comes back, it's a real fault, not " +
                    "just leftover history — and that's your proof to take it back to the shop.")
            } else {
                val names = remaining.joinToString(", ") { "${spellCode(it)}, ${kb(it).d}" }
                speak("I sent the clear, sir, but these came right back immediately: $names. That means it's an " +
                    "active fault, not old history — worth taking straight back to the shop that did the work.")
            }
        } catch (e: Exception) {
            Log.w(TAG, "clear codes error: ${e.message}")
            speak("Something went wrong clearing the codes, sir. Let's try that again in a moment.")
        } finally {
            obd.close()
        }
    }

    // ── emissions readiness ("is my car ready for inspection?") — Mode 01 PID 01 ─
    private val MON_CD = listOf(
        "Catalyst", "Heated catalyst", "Evaporative system", "Secondary air system",
        "A/C refrigerant", "Oxygen sensor", "Oxygen sensor heater", "E-G-R system"
    )

    private fun runReadiness(ctx: Context) {
        val obd = ObdBle(ctx)
        try {
            try { obd.connect() } catch (e: ObdBle.ObdException) { speak(connectError(e.code)); return }
            obd.send("ATSP0"); obd.send("0100", 8000)
            val d = pidData(obd.send("0101", 6000), 0x01)
            obd.close()
            if (d == null || d.size < 4) {
                speak("I couldn't read the readiness status, sir. Make sure the engine's on and try again."); return
            }
            val a = d[0]; val b = d[1]; val c = d[2]; val dd = d[3]
            val milOn = (a and 0x80) != 0
            val notReady = ArrayList<String>()
            if ((b and 0x01) != 0 && (b and 0x10) != 0) notReady.add("Misfire")        // continuous monitors
            if ((b and 0x02) != 0 && (b and 0x20) != 0) notReady.add("Fuel system")
            if ((b and 0x04) != 0 && (b and 0x40) != 0) notReady.add("Components")
            for (i in 0..7) if ((c and (1 shl i)) != 0 && (dd and (1 shl i)) != 0) notReady.add(MON_CD[i])

            val sb = StringBuilder()
            when {
                notReady.isEmpty() -> {
                    sb.append("Good news, sir — all your emissions monitors are complete, so the car is ready for inspection")
                    sb.append(if (milOn) ". But heads up: the check engine light is still on, and that fails inspection on its own — get that cleared up first. "
                              else ". You're good to go. ")
                }
                notReady.size == 1 && !milOn -> {
                    sb.append("Almost ready, sir — only the ${notReady[0]} monitor hasn't finished. Most states let you " +
                        "pass with one not ready, but drive it a bit more to be safe, then ask me again. ")
                }
                else -> {
                    sb.append("Not ready yet, sir. ${notReady.size} monitors still need to finish: ${notReady.joinToString(", ")}. ")
                    sb.append("Keep driving normally for a few more days, with some highway and some stop-and-go, then ask me again. ")
                    if (milOn) sb.append("And the check engine light is on, which fails inspection by itself until it's fixed. ")
                }
            }
            speak(sb.toString())
        } catch (e: Exception) {
            Log.w(TAG, "readiness error: ${e.message}")
            speak("Something went wrong checking readiness, sir. Let's try that again in a moment.")
        } finally {
            obd.close()
        }
    }

    // ── OBD decode helpers (ported from the A.C.E. web app) ─────────────────────
    private fun hexBytes(line: String): List<Int> =
        Regex("[0-9A-Fa-f]{2}").findAll(line).map { it.value.toInt(16) }.toList()

    /** Pull the data bytes after "41 <pid>" from a Mode-01 response. */
    private fun pidData(resp: String, pidByte: Int): List<Int>? {
        val cleaned = resp.replace(Regex("[\\r>]"), " ")
        for (ln in cleaned.split(Regex("\\s{2,}|\\n")).map { it.trim() }.filter { it.isNotEmpty() }) {
            val b = hexBytes(ln)
            val i = b.indexOf(0x41)
            if (i >= 0 && i + 1 < b.size && b[i + 1] == pidByte) return b.drop(i + 2)
        }
        return null
    }

    private fun pid(obd: ObdBle, code: String, decode: (List<Int>) -> Double): Double? {
        val r = obd.send(code)
        if (Regex("UNABLE|NO DATA|SEARCHING|ERROR|STOPPED|\\?").containsMatchIn(r) && !r.contains("41")) return null
        val pidByte = code.substring(2).toInt(16)
        val d = pidData(r, pidByte) ?: return null
        return try { if (d.isNotEmpty()) decode(d) else null } catch (_: Exception) { null }
    }

    private fun readVin(obd: ObdBle): String? {
        val r = obd.send("0902", 6000)
        val hex = hexBytes(r)
        val sb = StringBuilder()
        for (c in hex) if (c in 0x30..0x5A) sb.append(c.toChar())
        val s = sb.toString()
        Regex("[A-HJ-NPR-Z0-9]{17}").find(s)?.let { return it.value }
        return if (s.length >= 11) s.takeLast(17) else null
    }

    private fun readDtcs(obd: ObdBle): List<String> {
        val r = obd.send("03", 5000)
        val b = hexBytes(r.replace(Regex("[\\r>]"), " "))
        val codes = ArrayList<String>()
        val seen = HashSet<String>()
        var i = 0
        while (i < b.size) {                                  // CAN: each ECU replies "43 <count> <pairs>"
            if (b[i] == 0x43) {
                val count = if (i + 1 < b.size) b[i + 1] else 0
                i += 2
                var k = 0
                while (k < count && i + 1 < b.size) {
                    decodeDtc(b[i], b[i + 1])?.let { if (seen.add(it)) codes.add(it) }
                    i += 2; k++
                }
            } else i++
        }
        return codes
    }

    private fun decodeDtc(a: Int, bb: Int): String? {
        if (a == 0 && bb == 0) return null
        val L = charArrayOf('P', 'C', 'B', 'U')[(a shr 6) and 3]
        return "" + L + ((a shr 4) and 3) +
            Integer.toHexString(a and 0xF).uppercase() +
            Integer.toHexString(bb shr 4).uppercase() +
            Integer.toHexString(bb and 0xF).uppercase()
    }

    // ── knowledge base + verdict (ported from the A.C.E. web app) ───────────────
    private data class Dtc(val d: String, val s: String, val fix: String)
    private val DTC_KB: Map<String, Dtc> = mapOf(
        "P0171" to Dtc("System Too Lean (Bank 1)", "medium", "Check vacuum/intake leaks, dirty MAF, weak fuel pump/filter, PCV."),
        "P0174" to Dtc("System Too Lean (Bank 2)", "medium", "Same family as P0171 — vacuum leaks, MAF, fuel delivery."),
        "P0300" to Dtc("Random/Multiple Cylinder Misfire", "high", "Check spark plugs/coils, fuel delivery, vacuum leak. Can damage the catalytic converter."),
        "P0128" to Dtc("Coolant Thermostat (below regulating temp)", "low", "Usually a stuck-open thermostat. Cheap fix; not urgent."),
        "P0420" to Dtc("Catalyst Efficiency Below Threshold (Bank 1)", "medium", "Check O2 sensors first, exhaust leaks, then the catalytic converter."),
        "P0430" to Dtc("Catalyst Efficiency Below Threshold (Bank 2)", "medium", "Same as P0420 for the other bank — verify O2 sensors before the cat."),
        "P0442" to Dtc("EVAP System Small Leak", "low", "Check the gas cap first, then EVAP hoses. Not a drivability issue."),
        "P0455" to Dtc("EVAP System Large Leak", "low", "Gas cap, then EVAP lines/purge valve. Emissions only."),
        "P0401" to Dtc("EGR Insufficient Flow", "medium", "Check EGR valve/passages for carbon clogging."),
        "P0491" to Dtc("Secondary Air Injection Insufficient Flow (Bank 1)", "medium", "Cold-start emissions system. Check combi valve, secondary-air pump, hoses. Won't hurt drivability but fails emissions."),
        "P0492" to Dtc("Secondary Air Injection Insufficient Flow (Bank 2)", "medium", "Same as P0491 for Bank 2 — combi valve, air pump, hoses."),
        "P05A0" to Dtc("Active Radiator Shutter 1: Stuck Open", "low", "Electric radiator/grille-shutter actuator. Not a safety issue when stuck open. Audi TSB 01-18-67 covers the 2017-2018 Q7 3.0T."),
        "P0011" to Dtc("Camshaft Timing Over-Advanced (Bank 1)", "medium", "Check engine oil level/quality, VVT/cam solenoid, timing."),
        "P0016" to Dtc("Crank/Cam Correlation (Bank 1)", "high", "Check timing chain/tensioner, cam/crank sensors. Don't ignore."),
        "P0101" to Dtc("MAF Circuit Range/Performance", "medium", "Clean or replace the MAF sensor; check intake for leaks."),
        "P0113" to Dtc("Intake Air Temp Sensor High", "low", "Check IAT sensor/wiring."),
        "P0135" to Dtc("O2 Sensor Heater (Bank 1 S1)", "low", "Usually the oxygen sensor heater circuit/sensor."),
        "P0217" to Dtc("Engine Over-Temperature", "high", "STOP if hot — check coolant level, thermostat, water pump, fans before driving."),
        "P0301" to Dtc("Cylinder 1 Misfire", "high", "Swap coil/plug to that cylinder; check injector/compression."),
        "P0302" to Dtc("Cylinder 2 Misfire", "high", "Coil/plug/injector on cyl 2."),
        "P0303" to Dtc("Cylinder 3 Misfire", "high", "Coil/plug/injector on cyl 3."),
        "P0304" to Dtc("Cylinder 4 Misfire", "high", "Coil/plug/injector on cyl 4."),
        "P0507" to Dtc("Idle RPM Higher Than Expected", "low", "Check for vacuum leaks; clean throttle body."),
        "P0700" to Dtc("Transmission Control System (request MIL)", "medium", "A transmission sub-code is stored — needs a trans-capable scan.")
    )

    private fun kb(code: String): Dtc =
        DTC_KB[code.uppercase()] ?: Dtc("(look up ${code.uppercase()} — not in Friday's on-board library)", "medium",
            "Have the exact definition confirmed before replacing parts.")

    private data class Verdict(val level: String, val reason: String)
    private fun verdict(live: Map<String, Double>, codes: List<String>): Verdict {
        val coolant = live["COOLANT"]; val volt = live["VOLT"]
        if ((coolant != null && coolant >= 115) || codes.any { it.uppercase() in setOf("P0217", "P0218") })
            return Verdict("stop", "Possible overheating or a severe engine fault — pull over safely.")
        if (codes.any { kb(it).s == "high" })
            return Verdict("caution", "A high-severity code is present — drive gently and get it looked at soon.")
        if (volt != null && volt < 11.5)
            return Verdict("caution", "Low system voltage — the battery or charging system may need attention.")
        if (codes.isNotEmpty())
            return Verdict("caution", "Stored codes present, but nothing safety-critical in the live data.")
        return Verdict("ok", "No safety red flags in the numbers.")
    }

    // ── spoken read-out (mirrors the A.C.E. app's speakReadings) ────────────────
    private fun cToF(c: Double): Int = (c * 9 / 5 + 32).roundToInt()
    private fun kmhToMph(k: Double): Int = (k * 0.621371).roundToInt()

    private fun narrate(live: Map<String, Double>, codes: List<String>, v: Verdict): String {
        val sb = StringBuilder("Here's your car, sir. ")
        live["FUEL"]?.let { sb.append("Fuel is at ${it.roundToInt()} percent. ") }
        live["COOLANT"]?.let {
            val f = cToF(it)
            sb.append("Coolant temperature ${f} degrees")
            sb.append(if (it >= 105) ", running warm. " else ". ")
        }
        live["VOLT"]?.let {
            sb.append("Battery ${oneDp(it)} volts")
            sb.append(if (it < 12.2) ", which is a little low. " else ". ")
        }
        live["RPM"]?.let { sb.append("Engine ${it.roundToInt()} R-P-M. ") }
        live["SPEED"]?.let { sb.append("Speed ${kmhToMph(it)} miles per hour. ") }
        live["LOAD"]?.let { sb.append("Engine load ${it.roundToInt()} percent. ") }
        live["THROTTLE"]?.let { sb.append("Throttle ${it.roundToInt()} percent. ") }
        live["LTFT"]?.let { sb.append("Long-term fuel trim ${it.roundToInt()} percent. ") }

        if (codes.isEmpty()) {
            sb.append("No trouble codes stored. ")
        } else {
            sb.append(if (codes.size == 1) "One trouble code: " else "${codes.size} trouble codes: ")
            for (c in codes) sb.append("${spellCode(c)}, ${kb(c).d}. ")
        }
        sb.append(
            when (v.level) {
                "ok" -> "Overall, safe to drive, sir. "
                "stop" -> "Important, sir — you should pull over. "
                else -> "Heads up, sir. "
            }
        )
        sb.append(v.reason)
        return sb.toString()
    }

    /** "P0491" → "P 0 4 9 1" so TTS reads it as a code, not a word. */
    private fun spellCode(code: String): String = code.toCharArray().joinToString(" ")
    private fun oneDp(x: Double): String = String.format(Locale.US, "%.1f", x)

    // ── report + email (reuses the A.C.E. backend /api/email) ───────────────────
    private fun buildReport(vin: String?, live: Map<String, Double>, codes: List<String>, v: Verdict): String {
        val date = SimpleDateFormat("MM/dd/yyyy, h:mm:ss a", Locale.US).format(Date())
        val b = StringBuilder()
        b.append("JARVIS VEHICLE DIAGNOSTIC REPORT\n")
        b.append("Generated: $date\n")
        b.append("Read by: Friday (hands-free, native OBD)\n")
        if (!vin.isNullOrBlank()) b.append("VIN     : $vin\n")
        b.append("\nSAFE TO DRIVE: ${v.level.uppercase()}\n${v.reason}\n")
        if (codes.isEmpty()) {
            b.append("\nTROUBLE CODES: none stored.\n")
        } else {
            b.append("\nTROUBLE CODES (${codes.size}):\n")
            for (c in codes) {
                val k = kb(c)
                b.append("  • $c — ${k.d} [${k.s} severity]\n    Fix: ${k.fix}\n")
            }
        }
        b.append("\nLIVE DATA:\n")
        live["RPM"]?.let { b.append("  RPM           : ${it.roundToInt()}\n") }
        live["SPEED"]?.let { b.append("  Speed         : ${kmhToMph(it)} mph\n") }
        live["COOLANT"]?.let { b.append("  Coolant       : ${it.roundToInt()} °C (${cToF(it)} °F)\n") }
        live["LOAD"]?.let { b.append("  Engine load   : ${it.roundToInt()} %\n") }
        live["THROTTLE"]?.let { b.append("  Throttle      : ${it.roundToInt()} %\n") }
        live["VOLT"]?.let { b.append("  Module voltage: ${oneDp(it)} V\n") }
        live["FUEL"]?.let { b.append("  Fuel level    : ${it.roundToInt()} %\n") }
        live["LTFT"]?.let { b.append("  Long fuel trim: ${it.roundToInt()} %\n") }
        return b.toString()
    }

    private fun emailReport(vin: String?, live: Map<String, Double>, codes: List<String>, v: Verdict) {
        val url = BuildConfig.ACE_EMAIL_URL
        if (url.isBlank()) return
        val body = buildReport(vin, live, codes, v)
        val subject = "JARVIS Vehicle Diagnostic" + if (!vin.isNullOrBlank()) " — VIN $vin" else ""
        try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 8000; c.readTimeout = 15000; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("User-Agent", "Mozilla/5.0")          // Cloudflare blocks the default UA
            val payload = JSONObject()
                .put("subject", subject).put("body", body)
                .put("vin", vin ?: "").put("verdict", v.level.uppercase())
                .put("codes", codes.joinToString(", "))
                .toString()
            c.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            Log.i(TAG, "car report email -> HTTP $code")
            c.disconnect()
        } catch (e: Exception) {
            Log.w(TAG, "car report email failed: ${e.message}")
        }
    }

    private fun speak(s: String) {
        Voice.forceSpeaker()
        Voice.say(s)
    }
}
