package com.macvision.fridayphone

import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Spoken-answer queries — "Friday, what time is it?", "what's the date?", "what's the weather?".
 * These need no argument (the phrase IS the whole command), so they're answered straight from the
 * on-device Vosk recognition — no Whisper round-trip. Time/date are fully offline; weather uses the
 * phone's last-known COARSE location + Open-Meteo (free, no API key).
 */
object QueryHandler {
    private const val TAG = ListenerService.TAG
    private val main = Handler(Looper.getMainLooper())

    /** Returns true if the text was a known query (and an answer was/# will be spoken via [say]). */
    fun handle(ctx: Context, text: String, say: (String) -> Unit): Boolean {
        val t = text.lowercase()
        return when {
            t.contains("weather") || t.contains("temperature") || t.contains("how hot") || t.contains("how cold") -> {
                speakWeather(ctx, say); true
            }
            t.contains(" date") || t.contains("what day") -> { say(spokenDate()); true }
            t.contains(" time") || t.contains("the time") -> { say(spokenTime()); true }
            else -> false
        }
    }

    private fun spokenTime(): String {
        val sdf = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US)
        return "It's ${sdf.format(java.util.Date())}, sir."
    }

    private fun spokenDate(): String {
        val sdf = java.text.SimpleDateFormat("EEEE, MMMM d", java.util.Locale.US)
        return "It's ${sdf.format(java.util.Date())}, sir."
    }

    // ── Weather (GPS/network location → Open-Meteo) ────────────────────────────
    private fun speakWeather(ctx: Context, say: (String) -> Unit) {
        val loc = lastLocation(ctx)
        if (loc == null) {
            say("I can't get your location yet, sir — make sure location is turned on.")
            return
        }
        Thread {
            try {
                val url = "https://api.open-meteo.com/v1/forecast?latitude=${loc.first}&longitude=${loc.second}" +
                    "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m" +
                    "&temperature_unit=fahrenheit&wind_speed_unit=mph&timezone=auto"
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 12000
                c.setRequestProperty("User-Agent", "Mozilla/5.0")
                val body = c.inputStream.bufferedReader().use { it.readText() }
                c.disconnect()
                val cur = org.json.JSONObject(body).getJSONObject("current")
                val temp = Math.round(cur.getDouble("temperature_2m")).toInt()
                val feels = Math.round(cur.optDouble("apparent_temperature", cur.getDouble("temperature_2m"))).toInt()
                val desc = wmo(cur.optInt("weather_code", -1))
                val feelsPart = if (Math.abs(feels - temp) >= 4) " It feels like $feels." else ""
                Log.i(TAG, "weather: $temp°F $desc (feels $feels) @ ${loc.first},${loc.second}")
                main.post { say("It's $temp degrees and $desc, sir.$feelsPart") }
            } catch (e: Exception) {
                Log.w(TAG, "weather fetch failed: ${e.message}")
                main.post { say("I couldn't get the weather right now, sir.") }
            }
        }.start()
    }

    /** Last-known location from the network/passive providers (COARSE is plenty; FINE if granted). Shared. */
    fun lastLocation(ctx: Context): Pair<Double, Double>? {
        val coarse = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val fine = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!coarse && !fine) { Log.w(TAG, "weather: no location permission"); return null }
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val provs = buildList {
            if (fine) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        var best: Location? = null
        for (p in provs) {
            try {
                val l = lm.getLastKnownLocation(p)
                if (l != null && (best == null || l.time > best!!.time)) best = l
            } catch (_: SecurityException) {} catch (_: Exception) {}
        }
        return best?.let { Pair(it.latitude, it.longitude) }
    }

    /** WMO weather code → a short spoken description. */
    private fun wmo(code: Int): String = when (code) {
        0 -> "clear"
        1 -> "mostly clear"
        2 -> "partly cloudy"
        3 -> "overcast"
        45, 48 -> "foggy"
        51, 53, 55 -> "drizzling"
        56, 57 -> "freezing drizzle"
        61 -> "light rain"
        63 -> "raining"
        65 -> "heavy rain"
        66, 67 -> "freezing rain"
        71 -> "light snow"
        73 -> "snowing"
        75 -> "heavy snow"
        77 -> "snow grains"
        80, 81 -> "rain showers"
        82 -> "heavy rain showers"
        85, 86 -> "snow showers"
        95 -> "thunderstorms"
        96, 99 -> "thunderstorms with hail"
        else -> "hard to say"
    }
}
