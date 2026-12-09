package com.macvision.fridayphone

/**
 * SpamGuard — Friday's incoming-call screener (on-device, offline, free).
 *
 * Decides, the instant a call rings, whether to let it RING through or auto-send it to VOICEMAIL.
 * Pure logic: given what the ring screen shows + the user's contacts/allow/block lists, return a verdict.
 * No network — the decision is local and instant so it fires inside the short ring window (a homelab
 * spam-lookup can tighten it later, but the base engine never depends on it).
 *
 * Policy (Les, 2026-12-09, REVISED): a caller NOT in his contacts — or a likely spoof / carrier-flagged
 * spam — makes Friday ASK him first ("this caller isn't in your contacts — send to voicemail?"), so legit
 * unknown callers (jobs, the VA, Millersville, the school) are NEVER auto-voicemailed without his say-so.
 * Only a number he EXPLICITLY blocked is auto-sent to voicemail. His own systems (JARVIS, Friday, Nova
 * City, Legion, Cipher…) are hard-whitelisted and always ring straight through.
 */
object SpamGuard {

    // ALLOW = ring through · ASK = Friday asks Les "send to voicemail?" (yes/no) · SCREEN = auto-voicemail (block-list only)
    enum class Verdict { ALLOW, ASK, SCREEN }
    data class Decision(val verdict: Verdict, val reason: String)

    /**
     * Trusted SYSTEM lines (last-10 digits) — our own agents / switchboards. Always ring through.
     *  • 3148877746 = JARVIS's Twilio line (TWILIO_FROM) AND the Nova City inbound switchboard (same number).
     *  • 3147883884 = Friday's dedicated line.
     * Legion dials out through Fonoster and Nova City residents through a Twilio pool; those numbers can vary,
     * so the NAME hints below + the user allow-list are the belt-and-suspenders for them. Add exact Fonoster/
     * Twilio FROM numbers here once confirmed for certainty.
     */
    val SYSTEM_NUMBERS = setOf("3148877746", "3147883884")

    /**
     * Trusted SYSTEM names — if the caller-ID text contains one of these, ring through even without a known
     * number (covers Nova City residents + Legion agents calling from a pooled line that shows a name).
     * These only ever ALLOW a call, so a rare false match just lets a call ring — never blocks a real one.
     */
    val SYSTEM_NAME_HINTS = listOf(
        "jarvis", "friday", "cipher", "nova city", "novacity", "nova", "legion",
        "caesar", "neo", "axiom", "aegis", "vulcan"
    )

    /** Carrier / caller-ID spam-label phrases that may appear on the ring screen (lowercased substring match). */
    val SPAM_LABELS = listOf(
        "scam likely", "spam", "suspected spam", "potential spam", "spam risk", "potential fraud",
        "fraud", "scam", "telemarketer", "robocall", "nuisance", "spam?"
    )

    fun last10(n: String?): String {
        val d = (n ?: "").filter { it.isDigit() }
        return if (d.length >= 10) d.takeLast(10) else d
    }

    /** Does the on-screen caller name resolve to one of the user's saved contacts? */
    private fun isContactName(low: String, contactNames: Set<String>): Boolean {
        if (low.length < 2) return false
        if (low in contactNames) return true
        // A full label ("john smith") may contain a contact key ("john"); require >=4 chars to avoid
        // short-name false matches ("al" inside "call"/"alabama").
        return contactNames.any { it.length >= 4 && (low == it || low.contains(it) || it.contains(low)) }
    }

    /**
     * The core decision. All digit sets are last-10. `contactNames` are lowercased.
     * `myNpaNxx` = the first 6 digits of the user's OWN number (area code + prefix), for neighbor-spoof
     * detection, or null to skip it. `screenUnknown` = send non-contacts to voicemail (Les's policy).
     */
    fun decide(
        name: String?,
        digits: String?,
        spamLabel: Boolean,
        contactNames: Set<String>,
        contactDigits: Set<String>,
        allowDigits: Set<String>,
        blockDigits: Set<String>,
        myNpaNxx: String?,
        screenUnknown: Boolean
    ): Decision {
        val l10 = last10(digits)
        val low = (name ?: "").lowercase().trim()

        // 1. Explicit user block wins over everything.
        if (l10.isNotEmpty() && l10 in blockDigits) return Decision(Verdict.SCREEN, "on your block list")

        // 2. Our own systems/agents (JARVIS escalations, Nova City, Legion, Friday) ALWAYS ring through.
        if (l10.isNotEmpty() && l10 in SYSTEM_NUMBERS) return Decision(Verdict.ALLOW, "one of your systems")
        if (low.isNotEmpty() && SYSTEM_NAME_HINTS.any { low.contains(it) })
            return Decision(Verdict.ALLOW, "one of your systems")

        // 3. User allow-list.
        if (l10.isNotEmpty() && l10 in allowDigits) return Decision(Verdict.ALLOW, "on your allow list")

        // 4. A saved contact (matched by number or by the name the dialer resolved).
        if (l10.isNotEmpty() && l10 in contactDigits) return Decision(Verdict.ALLOW, "a saved contact")
        if (low.isNotEmpty() && isContactName(low, contactNames)) return Decision(Verdict.ALLOW, "a saved contact")

        // 5. Carrier / caller-ID flagged it as spam → ASK before voicemail (he still approves).
        if (spamLabel) return Decision(Verdict.ASK, "flagged as spam by your carrier")

        // 6. Neighbor-spoofing: same area code + prefix as the user's own number (classic spam tell) → ASK.
        if (!myNpaNxx.isNullOrEmpty() && l10.length >= 6 && l10.take(6) == myNpaNxx)
            return Decision(Verdict.ASK, "a likely spoofed neighbor number")

        // 7. Policy: a caller not in contacts → ASK Les first (never auto-voicemail a possible job/VA/school call).
        if (screenUnknown) return Decision(Verdict.ASK, "not in your contacts")

        // 8. Screening narrowed off and nothing flagged it → let it ring.
        return Decision(Verdict.ALLOW, "no spam signal")
    }
}
