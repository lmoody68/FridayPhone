package com.macvision.fridayphone

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * Friday's agentic layer (v1) — real-world action, not just knowledge:
 *  • "theaters / restaurants / gas / coffee / pharmacy … near me" → uses GPS, finds the real places around
 *    Les via OpenStreetMap's Overpass API (free, no key), and speaks the closest few with distances.
 *  • "take me to / directions to / drive to <place>" → opens Google Maps turn-by-turn navigation.
 *
 * Called from the Whisper fallback on the ACCURATE transcript, so the request is clean. Returns true when it
 * handled the utterance (so the brain doesn't also answer).
 */
object PlacesAgent {
    private const val TAG = ListenerService.TAG
    private val main = Handler(Looper.getMainLooper())

    // spoken phrase → OSM amenity tag. Longest match wins (so "movie theater" beats "movie").
    private val AMENITY = mapOf(
        "movie theater" to "cinema", "movie theatre" to "cinema", "theater" to "cinema", "theatre" to "cinema",
        "cinema" to "cinema", "movies" to "cinema", "movie" to "cinema",
        "restaurant" to "restaurant", "place to eat" to "restaurant", "somewhere to eat" to "restaurant",
        "food" to "restaurant", "dinner" to "restaurant", "lunch" to "restaurant",
        "coffee shop" to "cafe", "coffee" to "cafe", "cafe" to "cafe",
        "gas station" to "fuel", "gas" to "fuel", "fuel" to "fuel",
        "pharmacy" to "pharmacy", "drug store" to "pharmacy", "drugstore" to "pharmacy",
        "hospital" to "hospital", "emergency room" to "hospital", "urgent care" to "clinic",
        "bank" to "bank", "atm" to "atm", "cash machine" to "atm",
        "grocery store" to "supermarket", "grocery" to "supermarket", "supermarket" to "supermarket",
        "bar" to "bar", "pub" to "bar", "hotel" to "hotel", "motel" to "hotel",
        "fast food" to "fast_food", "parking" to "parking"
    )
    private val LEAD = mapOf(
        "cinema" to "The closest movie theaters", "restaurant" to "Restaurants nearby", "cafe" to "Coffee nearby",
        "fuel" to "The nearest gas stations", "pharmacy" to "Nearby pharmacies", "hospital" to "The nearest hospitals",
        "clinic" to "Urgent care nearby", "bank" to "Nearby banks", "atm" to "The nearest ATMs",
        "supermarket" to "Grocery stores nearby", "bar" to "Bars nearby", "hotel" to "Hotels nearby",
        "fast_food" to "Fast food nearby", "parking" to "Parking nearby"
    )

    /** Returns true if this was a places/navigation request (and handled it). */
    fun handle(ctx: Context, text: String, say: (String) -> Unit): Boolean {
        val t = text.lowercase().trim()

        // ── Navigation: "take me to X", "directions to X", "drive to X", "get me to X", "how do I get to X" ──
        for (nt in listOf("take me to ", "directions to ", "give me directions to ", "drive to ",
                "get me to ", "how do i get to ", "navigate me to ", "route to ")) {
            val i = t.indexOf(nt)
            if (i >= 0) {
                val dest = t.substring(i + nt.length).trim().trimEnd('?', '.', '!', ',')
                if (dest.length >= 2) { openNav(ctx, dest); say("Starting directions to $dest, sir."); return true }
            }
        }

        // ── Places near me ──
        val nearish = listOf("near me", "nearby", "close by", "closest", "nearest", "around me",
            "near by", "around here", "close to me", "by me", "in the area").any { t.contains(it) }
        if (!nearish) return false
        val amenity = detectAmenity(t) ?: return false

        val loc = QueryHandler.lastLocation(ctx)
        if (loc == null) { say("I can't get your location yet, sir — make sure location is turned on."); return true }
        say("One moment, sir — finding the closest.")
        Thread {
            val list = overpass(amenity, loc.first, loc.second)
            main.post {
                if (list.isEmpty()) {
                    say("I couldn't find any nearby, sir — I'll open the map so you can look.")
                    openMapsSearch(ctx, t.replace(Regex("\\b(near me|nearby|closest|nearest|around me)\\b"), "").trim())
                } else {
                    val lead = LEAD[amenity] ?: "Nearby places"
                    val spoken = "$lead, sir: " +
                        list.take(3).joinToString(", ") { (d, n) -> "$n, ${fmtMi(d)}" } + "."
                    say(spoken)
                }
            }
        }.start()
        return true
    }

    private fun detectAmenity(t: String): String? {
        var best: String? = null; var bestLen = 0
        for ((k, v) in AMENITY) if (t.contains(k) && k.length > bestLen) { best = v; bestLen = k.length }
        return best
    }

    private fun fmtMi(mi: Double): String =
        if (mi < 0.1) "very close" else String.format(Locale.US, "%.1f miles", mi)

    /** Overpass: amenity nodes/ways within radius of (lat,lon) → sorted (distance_mi, name), nearest first. */
    private fun overpass(amenity: String, lat: Double, lon: Double, radiusM: Int = 12000): List<Pair<Double, String>> {
        val q = "[out:json][timeout:20];(" +
            "node[\"amenity\"=\"$amenity\"](around:$radiusM,$lat,$lon);" +
            "way[\"amenity\"=\"$amenity\"](around:$radiusM,$lat,$lon);" +
            ");out center 30;"
        return try {
            val c = URL("https://overpass-api.de/api/interpreter").openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.connectTimeout = 8000; c.readTimeout = 25000; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (FridayPhone)")
            c.outputStream.use { it.write(("data=" + URLEncoder.encode(q, "UTF-8")).toByteArray()) }
            val code = c.responseCode
            if (code !in 200..299) { Log.w(TAG, "overpass HTTP $code"); c.disconnect(); return emptyList() }
            val body = c.inputStream.bufferedReader().use { it.readText() }
            c.disconnect()
            val els = org.json.JSONObject(body).getJSONArray("elements")
            val out = ArrayList<Pair<Double, String>>()
            val seen = HashSet<String>()
            for (i in 0 until els.length()) {
                val el = els.getJSONObject(i)
                val tags = el.optJSONObject("tags") ?: continue
                val name = tags.optString("name", "").trim()
                if (name.isEmpty() || !seen.add(name.lowercase())) continue
                val center = el.optJSONObject("center")
                val plat = if (el.has("lat")) el.getDouble("lat") else center?.optDouble("lat") ?: continue
                val plon = if (el.has("lon")) el.getDouble("lon") else center?.optDouble("lon") ?: continue
                out.add(Pair(haversine(lat, lon, plat, plon), name))
            }
            out.sortBy { it.first }
            out
        } catch (e: Exception) { Log.w(TAG, "overpass: ${e.message}"); emptyList() }
    }

    private fun haversine(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 3958.8
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2)
        val dp = Math.toRadians(lat2 - lat1); val dl = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2)
        return r * 2 * Math.asin(Math.sqrt(a))
    }

    private fun openNav(ctx: Context, dest: String) {
        try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(dest)))
                .setPackage("com.google.android.apps.maps").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
        } catch (e: Exception) { openMapsSearch(ctx, dest) }
    }

    private fun openMapsSearch(ctx: Context, query: String) {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(query)))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {}
    }
}
