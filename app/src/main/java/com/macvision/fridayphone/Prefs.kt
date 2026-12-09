package com.macvision.fridayphone

import android.content.Context

/** Tiny shared-prefs wrapper. `listening` lets BootReceiver know whether to re-arm after reboot. */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("friday_prefs", Context.MODE_PRIVATE)

    var listening: Boolean
        get() = sp.getBoolean("listening", false)
        set(v) { sp.edit().putBoolean("listening", v).apply() }

    // ── Spam / call screening (SpamGuard) ──────────────────────────────────────
    /** Master switch for incoming-call screening. Default ON. */
    var spamGuardEnabled: Boolean
        get() = sp.getBoolean("spam_guard", true)
        set(v) { sp.edit().putBoolean("spam_guard", v).apply() }

    /** Send anyone NOT in contacts to voicemail (Les's policy). Default ON. */
    var screenUnknownCallers: Boolean
        get() = sp.getBoolean("screen_unknown", true)
        set(v) { sp.edit().putBoolean("screen_unknown", v).apply() }

    /** The user's own number (last-10), used for neighbor-spoof detection. Defaults to Les's cell. */
    var myNumber: String
        get() = sp.getString("my_number", "6366756833") ?: "6366756833"
        set(v) { sp.edit().putString("my_number", v).apply() }

    /** Numbers (last-10) the user explicitly BLOCKED — always sent to voicemail. */
    var blockList: Set<String>
        get() = sp.getStringSet("block_list", emptySet()) ?: emptySet()
        set(v) { sp.edit().putStringSet("block_list", v).apply() }

    /** Numbers (last-10) the user explicitly ALLOWED — always ring through. */
    var allowList: Set<String>
        get() = sp.getStringSet("allow_list", emptySet()) ?: emptySet()
        set(v) { sp.edit().putStringSet("allow_list", v).apply() }

    fun addBlocked(last10: String) {
        if (last10.isBlank()) return
        blockList = blockList + last10
        allowList = allowList - last10          // block overrides a prior allow
    }

    fun addAllowed(last10: String) {
        if (last10.isBlank()) return
        allowList = allowList + last10
        blockList = blockList - last10          // allow clears a prior block
    }
}
