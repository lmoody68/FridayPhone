package com.macvision.fridayphone

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * "Hey Friday, mirror my laptop" / "show me my laptop" → opens [MirrorActivity] full-screen on the laptop's
 * live MJPEG stream. "Friday, stop mirroring" / "close the mirror" → closes it. Fixed phrases, answered
 * straight from on-device recognition (no Whisper round-trip needed — there's no argument to transcribe).
 */
object ScreenMirror {
    private const val TAG = ListenerService.TAG

    private val STOP_WORDS = listOf("stop", "close", "exit", "turn off", "shut", "end the", "stop the")

    /** Returns a spoken confirmation, or null if this wasn't a mirror command. */
    fun handle(ctx: Context, text: String): String? {
        val t = text.lowercase()
        val mentionsMirror = t.contains("mirror")
        val showsLaptop = t.contains("show") &&
            (t.contains("laptop") || t.contains("computer") || t.contains("my pc"))
        if (!mentionsMirror && !showsLaptop) return null

        val isStop = STOP_WORDS.any { t.contains(it) } &&
            (mentionsMirror || t.contains("laptop") || t.contains("computer"))
        if (isStop) {
            return if (MirrorActivity.closeIfOpen()) "Closing the mirror, sir."
                   else "The laptop mirror isn't open, sir."
        }

        return try {
            ctx.startActivity(Intent(ctx, MirrorActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            Log.i(TAG, "screen mirror launched")
            "Mirroring your laptop, sir."
        } catch (e: Exception) {
            Log.w(TAG, "screen mirror launch: ${e.message}")
            "I couldn't open the mirror, sir."
        }
    }
}
