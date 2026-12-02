package com.macvision.fridayphone

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * "Hey Friday, ask <anything>" — the Alexa-style general assistant.
 *
 * Sends the question to JARVIS's own brain (VULCAN at vulcan.mac-vision.com, OpenAI-class router, keyless)
 * and speaks the answer back. Private and free — it runs on Les's own server, not a cloud assistant. This is
 * ADDITIVE: it only fires on the explicit "ask" trigger, so every existing command (calls, media, car, mirror)
 * is untouched.
 *
 * VULCAN contract:  POST /v1/complete  {user, system, cost_tier, task, max_tokens, temperature} -> {ok, text}
 */
object AskBrain {
    private const val TAG = ListenerService.TAG

    private const val SYSTEM =
        "You are Friday, Les's concise British-accented voice assistant. Answer in 1 to 3 short, spoken " +
        "sentences — plain text, no markdown, no lists, no emojis. Address him as 'sir' at most once. If you " +
        "are asked for real-time information you cannot know — live weather, current prices, today's news, or " +
        "live scores — say plainly that you don't have live data for that."

    /** Answer the question aloud, then call onDone (to restore ducked audio). Runs the network off-thread. */
    fun answer(ctx: Context, question: String, onDone: () -> Unit) {
        val q = question.trim()
        if (q.isEmpty()) {
            Voice.forceSpeaker(); Voice.say("I didn't catch the question, sir."); onDone(); return
        }
        Thread {
            val ans = try { callVulcan(q) } catch (e: Exception) { Log.w(TAG, "ask: ${e.message}"); null }
            Handler(Looper.getMainLooper()).post {
                Voice.forceSpeaker()
                Voice.say(ans ?: "I couldn't reach my brain just now, sir — try again in a moment.")
                onDone()
            }
        }.start()
    }

    private fun callVulcan(q: String): String? {
        val url = BuildConfig.ASK_URL
        if (url.isBlank()) { Log.w(TAG, "ask: no ASK_URL in build"); return null }
        val payload = JSONObject()
            .put("user", q).put("system", SYSTEM)
            .put("cost_tier", "free").put("task", "quick_answer")
            .put("max_tokens", 260).put("temperature", 0.4)
            .toString()
        // Two attempts: a transient Cloudflare challenge or a momentary provider blip self-heals on retry.
        for (attempt in 1..2) {
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.connectTimeout = 10000; c.readTimeout = 30000; c.doOutput = true
                c.instanceFollowRedirects = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("Accept", "application/json")
                c.setRequestProperty("User-Agent", "Mozilla/5.0")       // Cloudflare blocks the default UA
                c.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                val stream = if (code in 200..299) c.inputStream else c.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
                c.disconnect()
                if (code !in 200..299) { Log.w(TAG, "ask attempt $attempt HTTP $code: ${body.take(140)}"); continue }
                val j = JSONObject(body)
                if (!j.optBoolean("ok", false)) { Log.w(TAG, "ask attempt $attempt ok=false: ${body.take(140)}"); continue }
                val t = j.optString("text", "").trim()
                if (t.isEmpty()) { Log.w(TAG, "ask attempt $attempt empty text"); continue }
                return t
            } catch (e: Exception) {
                Log.w(TAG, "ask attempt $attempt ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        return null
    }
}
