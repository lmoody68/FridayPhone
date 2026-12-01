package com.macvision.fridayphone

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log

/**
 * Friday's "general assistant" brain. Turns a transcribed command (Whisper, or on-device Vosk fallback)
 * into a real phone action — launch an app, open a website in Chrome, or play music in VLC.
 *
 * Whisper MANGLES words: it hears the wake word "Friday" as "Freddy", "launch" as "Lunch", "Claude" as
 * "claw". So the parser does NOT trust the wake word's spelling — it scans for the first real command VERB
 * anywhere in the sentence (skipping a misheard wake word), fixes known homophones, and matches flexibly.
 *
 * Returns a short spoken confirmation, or null if the text wasn't a general command.
 */
object CommandRouter {
    private const val TAG = ListenerService.TAG
    const val CHROME_PKG = "com.android.chrome"
    const val VLC_PKG = "org.videolan.vlc"

    private val APP_ALIASES = mapOf(
        "chrome" to CHROME_PKG, "browser" to CHROME_PKG, "google chrome" to CHROME_PKG,
        "vlc" to VLC_PKG, "music" to VLC_PKG, "vlc player" to VLC_PKG, "v l c" to VLC_PKG,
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
        "spotify" to "com.spotify.music", "netflix" to "com.netflix.mediaclient",
        "claude" to "com.anthropic.claude", "claude desktop" to "com.anthropic.claude"
    )

    private val SITE_ALIASES = mapOf(
        "youtube" to "https://m.youtube.com", "google" to "https://www.google.com",
        "nasa" to "https://www.nasa.gov", "gmail" to "https://mail.google.com",
        "facebook" to "https://www.facebook.com", "twitter" to "https://www.x.com",
        "reddit" to "https://www.reddit.com", "amazon" to "https://www.amazon.com",
        "weather" to "https://www.weather.gov", "wikipedia" to "https://www.wikipedia.org",
        "yahoo" to "https://www.yahoo.com", "github" to "https://github.com"
    )

    private val TLDS = listOf(".com", ".org", ".net", ".gov", ".edu", ".io", ".co", ".us", ".tv", ".me", ".app", ".ai")
    private val LEAD = setOf("hey", "friday", "freddy", "fridays", "ok", "okay", "hi", "yo", "so", "um", "uh")
    // heard word → command verb (Whisper homophones included).
    private val VERB_ALIASES = mapOf(
        "play" to "play", "pay" to "play",
        "launch" to "launch", "lunch" to "launch", "lunche" to "launch", "launched" to "launch", "run" to "launch",
        "open" to "open", "opened" to "open", "start" to "open", "started" to "open",
        "go" to "go", "goto" to "go", "navigate" to "go", "browse" to "go", "visit" to "go",
        "search" to "search", "google" to "search", "look" to "search", "find" to "search"
    )
    // Whisper name homophones (word-boundary replaced in the target).
    private val NAME_FIX = mapOf("claw" to "claude", "clawed" to "claude", "cloud desktop" to "claude desktop")
    // Generic words that must NOT alone match an app (so "desktop" doesn't open "Remote Desktop Manager").
    private val GENERIC = setOf("desktop", "manager", "app", "application", "mobile", "pro", "plus", "the",
        "google", "phone", "player", "free", "studio", "home")

    /** Entry point. Returns a spoken confirmation, or null if this wasn't a general command. */
    fun handle(ctx: Context, raw: String): String? {
        val t = normalize(raw)
        if (t.isBlank()) return null
        // SCOPE camera voice control ("use scope", "zoom in/out", "capture", "stop scope") — checked
        // first so it owns "scope"/"zoom" before the app launcher sees them.
        ScopeControl.handle(ctx, t)?.let { return it }
        val words = t.split(" ").filter { it.isNotBlank() }
        // Find the FIRST real command verb anywhere (skips a misheard wake word like "freddy").
        var vi = -1; var verb = ""
        for ((i, w) in words.withIndex()) { val v = VERB_ALIASES[w]; if (v != null) { vi = i; verb = v; break } }
        if (vi < 0) { Log.i(TAG, "no command verb in: \"$t\""); return null }
        var rest = words.drop(vi + 1).joinToString(" ")
        for (f in listOf("to ", "up ", "the ", "a ", "my ", "on ", "over to ", "website ", "web site ")) rest = rest.removePrefix(f)
        rest = fixNames(rest.trim())
        Log.i(TAG, "router parsed verb='$verb' rest='$rest' (from \"$t\")")
        return when (verb) {
            "play" -> playMusic(ctx, rest)
            "launch" -> launchApp(ctx, rest)
                ?: if (looksLikeUrl(rest) || SITE_ALIASES.containsKey(rest)) openWebsite(ctx, rest) else null
            "open" -> if (looksLikeUrl(rest)) openWebsite(ctx, rest) else (launchApp(ctx, rest) ?: openWebsite(ctx, rest))
            "go" -> openWebsite(ctx, rest)
            "search" -> searchWeb(ctx, rest)
            else -> null
        }
    }

    private fun normalize(raw: String): String {
        val t = raw.lowercase()
            .replace(",", " ")
            .replace(Regex("[?!\"']+"), " ")
            .replace(Regex("\\.(\\s|$)"), " ")     // sentence/trailing period → space (keeps "nasa.com")
            .replace(Regex("\\bdot\\b"), ".")
            .replace(Regex("\\s*\\.\\s*"), ".")    // "nasa . com" → "nasa.com"
            .replace(Regex("\\s+"), " ")
            .trim()
        val words = t.split(" ").toMutableList()
        while (words.isNotEmpty() && words[0] in LEAD) words.removeAt(0)
        return words.joinToString(" ")
    }

    private fun fixNames(s: String): String {
        var r = s
        for ((k, v) in NAME_FIX) r = r.replace(Regex("\\b" + Regex.escape(k) + "\\b"), v)
        return r
    }

    private fun looksLikeUrl(s: String): Boolean =
        s.startsWith("http") || TLDS.any { s.contains(it) }

    // ── Actions ──────────────────────────────────────────────────────────────
    private fun launchApp(ctx: Context, name: String): String? {
        if (name.isBlank()) return null
        val pkg = resolveApp(ctx, name) ?: return null
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return null
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent); Log.i(TAG, "launched app $pkg ($name)")
            "Opening $name, sir."
        } catch (e: Exception) { Log.w(TAG, "launchApp $pkg: ${e.message}"); null }
    }

    private fun resolveApp(ctx: Context, name: String): String? {
        var n = fixNames(name.trim())
        for (s in listOf(" application", " app", " the app")) n = n.removeSuffix(s)
        n = n.removePrefix("the ").trim()
        if (n.isBlank()) return null
        APP_ALIASES[n]?.let { return it }
        return try {
            val pm = ctx.packageManager
            val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            var bestPkg: String? = null; var bestScore = 0
            for (a in apps) {
                val label = a.loadLabel(pm).toString().lowercase().trim()
                if (label.isBlank()) continue
                val pkg = a.activityInfo?.packageName ?: continue
                val score = when {
                    label == n -> 100
                    n.contains(label) && label.length >= 3 -> 80       // "claude desktop" contains label "claude"
                    label.contains(n) && n.length >= 3 -> 70
                    // token overlap — but a GENERIC word alone ("desktop") must not match
                    n.split(" ").any { it.length >= 4 && it !in GENERIC && label.contains(it) } -> 50
                    else -> 0
                }
                if (score > bestScore) { bestScore = score; bestPkg = pkg }
            }
            Log.i(TAG, "resolveApp('$n') -> $bestPkg (score=$bestScore)")
            if (bestScore >= 50) bestPkg else null
        } catch (e: Exception) { Log.w(TAG, "resolveApp($n): ${e.message}"); null }
    }

    private fun openWebsite(ctx: Context, target: String): String? {
        if (target.isBlank()) return null
        val url = buildUrl(target)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (isInstalled(ctx, CHROME_PKG)) intent.setPackage(CHROME_PKG)
        return try {
            ctx.startActivity(intent); Log.i(TAG, "opened $url")
            "Opening ${spokenSite(target)}, sir."
        } catch (e: Exception) {
            try {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "Opening ${spokenSite(target)}, sir."
            } catch (e2: Exception) { Log.w(TAG, "openWebsite $url: ${e2.message}"); null }
        }
    }

    private fun searchWeb(ctx: Context, query: String): String? {
        if (query.isBlank()) return null
        val url = "https://www.google.com/search?q=" + Uri.encode(query)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (isInstalled(ctx, CHROME_PKG)) intent.setPackage(CHROME_PKG)
        return try { ctx.startActivity(intent); "Searching for $query, sir." }
        catch (e: Exception) {
            try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Searching for $query, sir." }
            catch (e2: Exception) { null }
        }
    }

    private fun buildUrl(target: String): String {
        val raw = target.replace(" ", "")
        if (raw.startsWith("http")) return raw
        SITE_ALIASES[target.trim()]?.let { return it }
        // "nasa.com" → if the bare name is a known good site, use that (nasa.com is dead; nasa.gov is real).
        SITE_ALIASES[raw.substringBefore(".")]?.let { return it }
        if (TLDS.any { raw.contains(it) }) return "https://$raw"
        return "https://www.google.com/search?q=" + Uri.encode(target)   // unknown bare word → search
    }

    private fun spokenSite(target: String): String =
        target.replace("https://", "").replace("http://", "").removePrefix("www.").trim()

    private fun isInstalled(ctx: Context, pkg: String): Boolean =
        try { ctx.packageManager.getLaunchIntentForPackage(pkg) != null } catch (_: Exception) { false }

    // ── Music (VLC) ───────────────────────────────────────────────────────────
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
