package com.macvision.fridayphone

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log

/**
 * Friday's "general assistant" brain. Turns a transcribed natural-language command (from the Whisper
 * server, or the on-device Vosk fallback) into a real phone action — launch an app, open a website in
 * Chrome, or play music in VLC.
 *
 * Launching apps and opening URLs are plain Android intents (rock-solid). Playing a specific song/artist
 * inside VLC is driven by the accessibility service (FridayA11yService), tuned against VLC's real screens.
 *
 * Returns a short spoken confirmation string, or null if the text wasn't a general command (so the caller
 * can let it fall through to call-control handling).
 */
object CommandRouter {
    private const val TAG = ListenerService.TAG
    const val CHROME_PKG = "com.android.chrome"
    const val VLC_PKG = "org.videolan.vlc"

    // Spoken name → package, for the common apps. Unknown names fall back to a label search over installed
    // apps (QUERY_ALL_PACKAGES). Add aliases freely.
    private val APP_ALIASES = mapOf(
        "chrome" to CHROME_PKG, "browser" to CHROME_PKG, "google chrome" to CHROME_PKG,
        "vlc" to VLC_PKG, "music" to VLC_PKG, "vlc player" to VLC_PKG,
        "youtube" to "com.google.android.youtube",
        "gmail" to "com.google.android.gm", "email" to "com.google.android.gm",
        "maps" to "com.google.android.apps.maps", "google maps" to "com.google.android.apps.maps",
        "camera" to "com.sec.android.app.camera",
        "messages" to "com.google.android.apps.messaging", "text messages" to "com.google.android.apps.messaging",
        "phone" to "com.samsung.android.dialer", "dialer" to "com.samsung.android.dialer",
        "settings" to "com.android.settings",
        "calculator" to "com.sec.android.app.popupcalculator",
        "calendar" to "com.samsung.android.calendar",
        "clock" to "com.sec.android.app.clockpackage",
        "photos" to "com.google.android.apps.photos", "gallery" to "com.sec.android.gallery3d",
        "play store" to "com.android.vending", "whatsapp" to "com.whatsapp",
        "spotify" to "com.spotify.music", "netflix" to "com.netflix.mediaclient"
    )

    // Bare site words → full URL (so "go to youtube" works without a spoken ".com").
    private val SITE_ALIASES = mapOf(
        "youtube" to "https://m.youtube.com", "google" to "https://www.google.com",
        "nasa" to "https://www.nasa.gov", "gmail" to "https://mail.google.com",
        "facebook" to "https://www.facebook.com", "twitter" to "https://www.x.com",
        "reddit" to "https://www.reddit.com", "amazon" to "https://www.amazon.com",
        "weather" to "https://www.weather.gov", "wikipedia" to "https://www.wikipedia.org",
        "yahoo" to "https://www.yahoo.com", "github" to "https://github.com"
    )

    private val TLDS = listOf(".com", ".org", ".net", ".gov", ".edu", ".io", ".co", ".us", ".tv", ".me")

    /** Entry point. Returns a spoken confirmation, or null if this wasn't a general command. */
    fun handle(ctx: Context, raw: String): String? {
        var t = raw.lowercase().trim().trimEnd('.', '?', '!')
        if (t.isEmpty()) return null
        // Strip the wake word so "friday play X" and "play X" both parse.
        t = t.removePrefix("hey ").removePrefix("friday ").removePrefix("hey friday ").removePrefix("friday, ").trim()
        // normalize a spoken "dot" into "." so "nasa dot com" -> "nasa.com"
        val norm = t.replace(Regex("\\s+dot\\s+"), ".")

        return when {
            // ── PLAY MUSIC (VLC) ──
            t.startsWith("play ") || t == "play music" || t.startsWith("play music ") -> {
                val q = t.removePrefix("play music").removePrefix("play").trim()
                playMusic(ctx, q)
            }
            // ── WEBSITE: "go to X", "navigate to X", "open the website X", or an explicit domain ──
            t.startsWith("go to ") || t.startsWith("navigate to ") ||
                t.startsWith("open the website ") || t.startsWith("open website ") ||
                t.startsWith("browse to ") -> openWebsite(ctx, afterVerb(norm))
            t.startsWith("search ") || t.startsWith("google ") || t.startsWith("look up ") ->
                searchWeb(ctx, afterVerb(t))
            // ── LAUNCH / OPEN / START an app (or a website if the target looks like a URL) ──
            t.startsWith("launch ") || t.startsWith("open ") || t.startsWith("start ") -> {
                val target = afterVerb(t)
                val targetNorm = afterVerb(norm)
                if (looksLikeUrl(targetNorm)) openWebsite(ctx, targetNorm)
                else launchApp(ctx, target) ?: run {
                    // not a known/installed app — treat a bare word as a site as a last resort
                    if (SITE_ALIASES.containsKey(target)) openWebsite(ctx, target) else null
                }
            }
            else -> null
        }
    }

    private fun afterVerb(t: String): String =
        t.substringAfter(' ', "").trim()
            .removePrefix("to ").removePrefix("the website ").removePrefix("website ").trim()

    private fun looksLikeUrl(s: String): Boolean =
        s.startsWith("http") || TLDS.any { s.contains(it) } || s.replace(" ", "").let { w -> TLDS.any { w.endsWith(it) } }

    // ── Actions ──────────────────────────────────────────────────────────────
    private fun launchApp(ctx: Context, name: String): String? {
        val pkg = resolveApp(ctx, name) ?: return null
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return null
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            Log.i(TAG, "launched app $pkg ($name)")
            "Opening $name, sir."
        } catch (e: Exception) { Log.w(TAG, "launchApp $pkg: ${e.message}"); null }
    }

    private fun resolveApp(ctx: Context, name: String): String? {
        val n = name.trim()
        APP_ALIASES[n]?.let { return it }
        // Fall back to a label search over launchable apps (needs QUERY_ALL_PACKAGES).
        return try {
            val pm = ctx.packageManager
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(main, 0)
            apps.firstOrNull {
                it.loadLabel(pm).toString().lowercase().let { l -> l == n || l.contains(n) }
            }?.activityInfo?.packageName
        } catch (e: Exception) { Log.w(TAG, "resolveApp($n): ${e.message}"); null }
    }

    private fun openWebsite(ctx: Context, target: String): String? {
        if (target.isBlank()) return null
        val url = buildUrl(target) ?: return null
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Prefer Chrome; fall back to the default browser if Chrome isn't resolvable.
        if (isInstalled(ctx, CHROME_PKG)) intent.setPackage(CHROME_PKG)
        return try {
            ctx.startActivity(intent); Log.i(TAG, "opened website $url")
            "Opening ${spokenSite(target)}, sir."
        } catch (e: Exception) {
            // Chrome set but failed → retry with the default browser
            try {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "Opening ${spokenSite(target)}, sir."
            } catch (e2: Exception) { Log.w(TAG, "openWebsite $url: ${e2.message}"); null }
        }
    }

    private fun searchWeb(ctx: Context, query: String): String? {
        if (query.isBlank()) return null
        val url = "https://www.google.com/search?q=" + Uri.encode(query)
        return openWebsiteRaw(ctx, url, "Searching for $query, sir.")
    }

    private fun openWebsiteRaw(ctx: Context, url: String, say: String): String? {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (isInstalled(ctx, CHROME_PKG)) intent.setPackage(CHROME_PKG)
        return try { ctx.startActivity(intent); say } catch (e: Exception) {
            try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); say }
            catch (e2: Exception) { null }
        }
    }

    private fun buildUrl(target: String): String? {
        val raw = target.replace(" ", "")
        if (raw.startsWith("http")) return raw
        SITE_ALIASES[target.trim()]?.let { return it }
        if (TLDS.any { raw.contains(it) }) return "https://$raw"
        // bare word, unknown → google it rather than guessing a domain
        return "https://www.google.com/search?q=" + Uri.encode(target)
    }

    private fun spokenSite(target: String): String =
        target.replace("https://", "").replace("http://", "").removePrefix("www.").trim()

    private fun isInstalled(ctx: Context, pkg: String): Boolean =
        try { ctx.packageManager.getLaunchIntentForPackage(pkg) != null } catch (_: Exception) { false }

    // ── Music (VLC) ───────────────────────────────────────────────────────────
    /**
     * Launch VLC and hand the query to the accessibility navigator, which taps VLC's search and plays the
     * first result. The deep navigation lives in FridayA11yService.playInVlc() (tuned against VLC's screens).
     */
    private fun playMusic(ctx: Context, query: String): String? {
        val launch = ctx.packageManager.getLaunchIntentForPackage(VLC_PKG)
        if (launch == null) { Log.w(TAG, "VLC not installed"); return "I can't find V L C, sir." }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(launch)
            Log.i(TAG, "VLC launched; pending play query='$query'")
            FridayA11yService.instance?.playInVlc(query)
            if (query.isBlank()) "Opening your music, sir." else "Playing $query, sir."
        } catch (e: Exception) { Log.w(TAG, "playMusic: ${e.message}"); null }
    }
}
