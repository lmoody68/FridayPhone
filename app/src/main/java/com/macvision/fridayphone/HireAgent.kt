package com.macvision.fridayphone

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * "Hey Friday, hire a resident named Marcus who runs the newspaper" — the no-code "fake AI employee" command.
 *
 * Speaks a one-sentence description to the Nova City hire API (novacity-hire.mac-vision.com, token-gated,
 * running on the live-city box CT242). The API turns it into a full resident via VULCAN, adds them to the
 * living city, and restarts it so they wake up — then Friday speaks back who was hired.
 *
 * ADDITIVE + SAFE: it only fires on an explicit "hire a resident/employee …" trigger, and it touches nothing
 * in the real world — it just adds a scored citizen to Les's contained Nova City experiment.
 *
 *   POST /hire  {description}  header X-Hire-Token  ->  {ok, name, title, code, spoken}
 */
object HireAgent {
    private const val TAG = ListenerService.TAG

    // "hire [me] [a/an/another] [new] resident/employee/citizen/worker/person, <the rest is the description>"
    private val TRIGGER = Regex(
        """\bhire\s+(?:me\s+)?(?:a|an|another)?\s*(?:new\s+)?""" +
        """(?:resident|employee|citizen|worker|person|character|staffer|villager)\b[,:]?\s*(.*)""",
        RegexOption.IGNORE_CASE)

    /** If `text` is a hire request, kick it off (async) and return true; otherwise return false (not handled). */
    fun handle(ctx: Context, text: String, onDone: () -> Unit): Boolean {
        val m = TRIGGER.find(text.trim()) ?: return false
        val desc = m.groupValues.getOrNull(1)?.trim().orEmpty()
        Voice.forceSpeaker()
        if (desc.length < 3) {   // trigger heard but no "who" — prompt instead of hiring a blank
            Voice.say("Who should I hire, sir? Say: hire a resident named, then who they are.")
            onDone(); return true
        }
        Voice.say("Hiring them into Nova City, sir — one moment.")
        Thread {
            val spoken = try { postHire(desc) } catch (e: Exception) { Log.w(TAG, "hire: ${e.message}"); null }
            Handler(Looper.getMainLooper()).post {
                Voice.forceSpeaker()
                Voice.say(spoken ?: "I couldn't reach Nova City just now, sir — try again in a moment.")
                onDone()
            }
        }.start()
        return true
    }

    private fun postHire(description: String): String? {
        val url = BuildConfig.HIRE_URL
        if (url.isBlank()) { Log.w(TAG, "hire: no HIRE_URL in build"); return null }
        val payload = JSONObject().put("description", description).toString()
        for (attempt in 1..2) {
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.connectTimeout = 10000; c.readTimeout = 45000; c.doOutput = true   // VULCAN + city restart can be slow
                c.instanceFollowRedirects = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("Accept", "application/json")
                c.setRequestProperty("User-Agent", "Mozilla/5.0")                      // Cloudflare blocks the default UA
                if (BuildConfig.HIRE_TOKEN.isNotBlank()) c.setRequestProperty("X-Hire-Token", BuildConfig.HIRE_TOKEN)
                c.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                val stream = if (code in 200..299) c.inputStream else c.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
                c.disconnect()
                if (code !in 200..299) { Log.w(TAG, "hire attempt $attempt HTTP $code: ${body.take(160)}"); continue }
                val j = JSONObject(body)
                if (!j.optBoolean("ok", false)) { Log.w(TAG, "hire attempt $attempt ok=false: ${body.take(160)}"); continue }
                val spoken = j.optString("spoken", "").trim()
                return spoken.ifEmpty { "Hired ${j.optString("name", "a new resident")} into Nova City, sir." }
            } catch (e: Exception) {
                Log.w(TAG, "hire attempt $attempt ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        return null
    }
}
