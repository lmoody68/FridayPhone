package com.macvision.fridayphone

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Voice bridge from Friday to the SCOPE camera app (com.macvision.scope).
 * Recognizes "use scope", "zoom in/out", "zoom to N", "capture/enhance", "stop scope" and fires an
 * explicit-component intent at SCOPE's MainActivity (which is singleTask → live control via onNewIntent).
 *
 * Checked FIRST in CommandRouter, so SCOPE owns the words "scope" and "zoom" before the app launcher sees them.
 */
object ScopeControl {
    private const val PKG = "com.macvision.scope"
    private const val CLS = "com.macvision.scope.MainActivity"
    const val OPEN = "com.macvision.scope.OPEN"
    const val ZOOM = "com.macvision.scope.ZOOM"
    const val CAPTURE = "com.macvision.scope.CAPTURE"
    const val STOP = "com.macvision.scope.STOP"

    /** `t` is CommandRouter's normalized text (wake word stripped, lowercased). Returns a spoken
     *  confirmation if this was a SCOPE command, else null so other routing can try. */
    fun handle(ctx: Context, t: String): String? {
        val hasScope = t.contains("scope") || t.contains("telescope")
        return when {
            hasScope && (t.contains("stop") || t.contains("close") || t.contains("exit") ||
                         t.contains("quit") || t.contains(" off")) -> {
                fire(ctx, STOP); "Closing scope, sir."
            }
            t.contains("capture") || t.contains("snapshot") || t.contains("enhance") ||
                t.endsWith("snap") || t.contains("snap ") ||
                (hasScope && (t.contains("photo") || t.contains("picture") || t.contains("shoot"))) -> {
                fire(ctx, CAPTURE) { it.putExtra("enhance", true) }; "Capturing and enhancing, sir."
            }
            t.contains("zoom") -> {
                val out = t.contains("out") || t.contains("back") || t.contains("wider")
                val num = Regex("(\\d{1,2})").find(t.substringAfter("zoom"))?.groupValues?.get(1)?.toIntOrNull()
                when {
                    num != null && (t.contains("to ") || t.contains("${num}x") || t.contains("$num x")) -> {
                        fire(ctx, ZOOM) { it.putExtra("ratio", num.toFloat()) }; "Zooming to $num times, sir."
                    }
                    out -> { fire(ctx, ZOOM) { it.putExtra("dir", "out") }; "Zooming out, sir." }
                    else -> { fire(ctx, ZOOM) { it.putExtra("dir", "in") }; "Zooming in, sir." }
                }
            }
            hasScope -> { fire(ctx, OPEN); "Scope online, sir." }
            else -> null
        }
    }

    private fun fire(ctx: Context, action: String, extras: ((Intent) -> Unit)? = null) {
        try {
            val i = Intent(action).setClassName(PKG, CLS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            extras?.invoke(i)
            ctx.startActivity(i)
            Log.i("SCOPE", "fired $action")
        } catch (e: Exception) {
            Log.w("SCOPE", "fire $action failed (is SCOPE installed?): ${e.message}")
        }
    }
}
