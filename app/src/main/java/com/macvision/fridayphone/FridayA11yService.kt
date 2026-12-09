package com.macvision.fridayphone

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Friday's hands. An AccessibilityService can read the on-screen node tree and tap buttons that
 * no public API can reach — specifically Google Voice's own "Hang up" control (GV runs a
 * self-managed VoIP call, so TelecomManager.endCall() does not end it; the proven fix is to click
 * GV's button). It also serves as the fallback tap for the incoming-call Accept / Decline controls.
 *
 * It reacts to nothing on its own; [clickCallButton] is called on demand by [CallController] when a
 * voice command fires. Targets were captured on the A15 (2026-11-24):
 *   GV in-call hang up : content-desc "Hang up" (no resource-id — Jetpack Compose)
 *   incoming accept    : com.android.systemui:id/accept_btn (desc "Accept")
 *   incoming decline   : com.android.systemui:id/end_call_btn (desc "End call")
 */
class FridayA11yService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
        Log.i(ListenerService.TAG, "Friday accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* on-demand only */ }
    override fun onInterrupt() { }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * Search every window's node tree for a button by resource-id (exact) or content-description
     * (case-insensitive contains) and click it (or its nearest clickable ancestor). Returns true on
     * the first successful click.
     */
    fun clickCallButton(resIds: List<String>, descs: List<String>, pkgs: List<String> = emptyList(),
                        allowEndish: Boolean = false): Boolean {
        val roots = ArrayList<AccessibilityNodeInfo>()
        try { rootInActiveWindow?.let { roots.add(it) } } catch (_: Exception) {}
        try { windows?.forEach { w -> try { w.root?.let { roots.add(it) } } catch (_: Exception) {} } } catch (_: Exception) {}

        // Always log the candidate clickables (restricted to the allowed packages) so the real
        // End button can be identified even when a match is wrong.
        logClickables(roots, pkgs)

        // 1) by resource-id — only inside the allowed packages (never a random foreground app)
        for (root in roots) for (id in resIds) {
            try {
                root.findAccessibilityNodeInfosByViewId(id)?.forEach { n ->
                    if (pkgOk(n, pkgs) && clickNodeOrAncestor(n)) { logClicked("id=$id", n); return true }
                }
            } catch (_: Exception) {}
        }
        // 2) by content-description / text
        val lower = descs.map { it.lowercase() }
        for (root in roots) {
            val n = findByDesc(root, lower, pkgs)
            if (n != null && clickNodeOrAncestor(n)) { logClicked("desc", n); return true }
        }
        // 3) aggressive: any clickable node whose id/desc/text contains an end-call keyword.
        //    OPT-IN ONLY (hang-up / decline). NEVER for Speaker or Answer — otherwise a missed
        //    Speaker tap falls through to "End call" and hangs up the call (the outbound-dial bug).
        if (allowEndish) {
            val endish = listOf("end call", "end_call", "endcall", "hang up", "hangup", "hang_up",
                                "disconnect", "end button", "endbutton", "leave call", "reject")
            for (root in roots) {
                val n = findEndish(root, endish, pkgs)
                if (n != null && clickNodeOrAncestor(n)) { logClicked("endish", n); return true }
            }
        }
        Log.w(ListenerService.TAG, "a11y: no matching call button found")
        return false
    }

    /**
     * True when an editable text field currently has input focus — i.e. Les is typing or DICTATING
     * into an app (e.g. the Claude Code prompt box). Used to suppress ONLY the outbound-call command
     * so dictation that contains "call <name>" can't dial. Reads the live foreground window.
     */
    /**
     * True when the foreground app is one Les dictates INTO (notably the Claude Code app, whose own
     * name is also "Friday"). Claude's prompt box doesn't expose an editable a11y node, so the reliable
     * tell is simply that its window is in front. Used to suppress ONLY the outbound-call command.
     */
    fun isDictationAppForeground(): Boolean {
        return try {
            val pkg = rootInActiveWindow?.packageName?.toString()
            val hit = pkg != null && DICTATION_APPS.any { pkg == it }
            if (hit) Log.i(ListenerService.TAG, "dictation app foreground: $pkg — outbound call suppressed")
            hit
        } catch (_: Exception) { false }
    }

    /**
     * Read the incoming-call screen and return the caller the dialer already resolved — the saved
     * contact NAME if the number is known, otherwise the raw number — for "Friday, who's calling?".
     * Walks the ring screen's node tree (call packages only), skips UI chrome ("Incoming call",
     * button labels, SIM/carrier), and returns the caller: a name-looking text (biggest on screen,
     * the caller label is the largest font) wins; else a phone number; else the largest text. The
     * dialer does the contact lookup for us, so whatever it displays is exactly what Les wants read.
     * Returns null if nothing usable is on screen.
     */
    fun readCallerId(): String? {
        val pkgs = listOf(
            "com.samsung.android.incallui", "com.android.incallui",
            "com.samsung.android.dialer", "com.android.dialer", "com.google.android.dialer",
            "com.android.systemui", "com.google.android.apps.googlevoice"
        )
        val roots = ArrayList<AccessibilityNodeInfo>()
        try { rootInActiveWindow?.let { roots.add(it) } } catch (_: Exception) {}
        try { windows?.forEach { w -> try { w.root?.let { roots.add(it) } } catch (_: Exception) {} } } catch (_: Exception) {}

        // Known ring-screen chrome — never the caller. Case-insensitive substring match.
        val chrome = listOf(
            "incoming", "swipe", "answer", "decline", "reject", "ignore", "remind", "message",
            "reply", "silence", "call back", "add call", "hold", "mute", "keypad", "speaker",
            "video", "calling via", "google voice", "mobile", "sim ", "sim1", "sim2", "dual",
            "carrier", "voicemail", "contacts", "emergency", "slide", "end call", "hang up",
            "on hold", "merge", "record", "bluetooth", "to answer", "to decline"
        )
        data class Cand(val text: String, val area: Int, val digits: Int, val letters: Int)
        val cands = ArrayList<Cand>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            if (pkgOk(n, pkgs)) {
                val t = n.text?.toString()?.trim()
                if (!t.isNullOrBlank() && t.length in 2..40) {
                    val low = t.lowercase()
                    if (chrome.none { low.contains(it) }) {
                        val b = android.graphics.Rect(); n.getBoundsInScreen(b)
                        cands.add(Cand(t, b.width() * b.height(),
                            t.count { it.isDigit() }, t.count { it.isLetter() }))
                    }
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        for (r in roots) walk(r)
        if (cands.isEmpty()) { Log.i(ListenerService.TAG, "readCallerId: no caller text on ring screen"); return null }

        // A real NAME (has letters, not mostly digits) is best — read the biggest one (caller label).
        val nameCand = cands.filter { it.letters >= 2 && it.digits < 7 }.maxByOrNull { it.area }
        val numberCand = cands.filter { it.digits >= 7 }.maxByOrNull { it.digits }
        val best = nameCand ?: numberCand ?: cands.maxByOrNull { it.area }
        Log.i(ListenerService.TAG, "readCallerId: cands=${cands.map { "'${it.text}'(a=${it.area})" }} -> '${best?.text}'")
        return best?.text
    }

    /** What SpamGuard reads off the ring screen. */
    data class IncomingScreen(val name: String?, val number: String?, val spam: Boolean)

    /**
     * Scan the incoming-call screen for SpamGuard: the caller NAME the dialer resolved, the longest NUMBER
     * shown, and whether a carrier / caller-ID SPAM label is present. One tree walk (call packages only).
     * Returns null if no call-UI text is on screen yet (→ fail OPEN: we can't confirm it's spam, so let it ring).
     */
    fun scanRingScreen(): IncomingScreen? {
        val pkgs = listOf(
            "com.samsung.android.incallui", "com.android.incallui",
            "com.samsung.android.dialer", "com.android.dialer", "com.google.android.dialer",
            "com.android.systemui", "com.google.android.apps.googlevoice"
        )
        val roots = ArrayList<AccessibilityNodeInfo>()
        try { rootInActiveWindow?.let { roots.add(it) } } catch (_: Exception) {}
        try { windows?.forEach { w -> try { w.root?.let { roots.add(it) } } catch (_: Exception) {} } } catch (_: Exception) {}
        if (roots.isEmpty()) return null

        val chrome = listOf(
            "incoming", "swipe", "answer", "decline", "reject", "ignore", "remind", "message",
            "reply", "silence", "call back", "add call", "hold", "mute", "keypad", "speaker",
            "video", "calling via", "google voice", "mobile", "sim ", "sim1", "sim2", "dual",
            "carrier", "voicemail", "contacts", "emergency", "slide", "end call", "hang up",
            "on hold", "merge", "record", "bluetooth", "to answer", "to decline"
        )
        data class Cand(val text: String, val area: Int, val digits: Int, val letters: Int)
        val cands = ArrayList<Cand>()
        var spam = false
        var sawAny = false
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            if (pkgOk(n, pkgs)) {
                val t = n.text?.toString()?.trim()
                if (!t.isNullOrBlank()) {
                    sawAny = true
                    val low = t.lowercase()
                    // A spam label often sits on its OWN line → check every text node, before the chrome filter.
                    if (SpamGuard.SPAM_LABELS.any { low.contains(it) }) spam = true
                    if (t.length in 2..40 && chrome.none { low.contains(it) }) {
                        val b = android.graphics.Rect(); n.getBoundsInScreen(b)
                        cands.add(Cand(t, b.width() * b.height(), t.count { it.isDigit() }, t.count { it.isLetter() }))
                    }
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        for (r in roots) walk(r)
        if (!sawAny) return null   // no call-package text on screen → not the ring UI → fail open

        val nameCand = cands.filter { it.letters >= 2 && it.digits < 7 }.maxByOrNull { it.area }
        val numberCand = cands.filter { it.digits >= 7 }.maxByOrNull { it.digits }
        val name = nameCand?.text
        val number = numberCand?.text?.filter { it.isDigit() }
        Log.i(ListenerService.TAG, "scanRingScreen: name='$name' number='$number' spam=$spam cands=${cands.size}")
        return IncomingScreen(name, number, spam)
    }

    fun isTextInputFocused(): Boolean {
        val roots = ArrayList<AccessibilityNodeInfo>()
        try { rootInActiveWindow?.let { roots.add(it) } } catch (_: Exception) {}
        try { windows?.forEach { w -> try { w.root?.let { roots.add(it) } } catch (_: Exception) {} } } catch (_: Exception) {}
        Log.i(ListenerService.TAG, "a11y windows: " + roots.joinToString { "${it.packageName}" })
        // 1) the global input-focused node, per window root
        for (r in roots) {
            try {
                val f = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (f != null) {
                    val ed = f.isEditable || (f.className?.toString()?.contains("EditText", true) == true)
                    Log.i(ListenerService.TAG, "a11y INPUT-focus pkg=${f.packageName} cls=${f.className} editable=${f.isEditable} -> ed=$ed")
                    if (ed) return true
                }
            } catch (_: Exception) {}
        }
        // 2) fallback: any focused, editable node anywhere in the trees
        for (r in roots) if (searchFocusedEditable(r)) { Log.i(ListenerService.TAG, "a11y found focused editable (deep)"); return true }
        return false
    }

    private fun searchFocusedEditable(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        try {
            if (node.isFocused && (node.isEditable ||
                    (node.className?.toString()?.contains("EditText", true) == true))) return true
        } catch (_: Exception) {}
        for (i in 0 until node.childCount) {
            if (searchFocusedEditable(node.getChild(i))) return true
        }
        return false
    }

    /** True if no package filter, or the node belongs to one of the allowed packages. */
    private fun pkgOk(n: AccessibilityNodeInfo?, pkgs: List<String>): Boolean {
        if (pkgs.isEmpty()) return true
        val p = n?.packageName?.toString() ?: return false
        return pkgs.any { p == it || p.contains(it) }
    }

    private fun logClicked(how: String, n: AccessibilityNodeInfo?) {
        Log.i(ListenerService.TAG, "a11y CLICKED ($how) pkg=${n?.packageName} id=${n?.viewIdResourceName} " +
            "desc='${n?.contentDescription}' text='${n?.text}' cls=${n?.className}")
    }

    /** Any clickable node (in an allowed package) whose id/desc/text contains an end-call keyword. */
    private fun findEndish(node: AccessibilityNodeInfo?, keys: List<String>, pkgs: List<String>): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isClickable && pkgOk(node, pkgs)) {
            val hay = ((node.viewIdResourceName ?: "") + "|" +
                       (node.contentDescription ?: "") + "|" + (node.text ?: "")).lowercase()
            if (keys.any { hay.contains(it) }) return node
        }
        for (i in 0 until node.childCount) {
            val r = findEndish(node.getChild(i), keys, pkgs)
            if (r != null) return r
        }
        return null
    }

    /** Diagnostic: log clickable nodes (restricted to the allowed packages) — pkg/id/desc/text/bounds. */
    private fun logClickables(roots: List<AccessibilityNodeInfo>, pkgs: List<String>) {
        var count = 0
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || count > 80) return
            if (n.isClickable && pkgOk(n, pkgs)) {
                val b = android.graphics.Rect(); n.getBoundsInScreen(b)
                Log.i(ListenerService.TAG, "NODE pkg=${n.packageName} id=${n.viewIdResourceName} " +
                    "desc='${n.contentDescription}' text='${n.text}' cls=${n.className} bounds=$b")
                count++
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        Log.i(ListenerService.TAG, "=== a11y clickables in call pkgs (roots=${roots.size}) ===")
        for (r in roots) walk(r)
    }

    private fun findByDesc(node: AccessibilityNodeInfo?, descsLower: List<String>, pkgs: List<String>): AccessibilityNodeInfo? {
        if (node == null) return null
        if (pkgOk(node, pkgs)) {
            val cd = node.contentDescription?.toString()?.lowercase()
            val tx = node.text?.toString()?.lowercase()             // some controls (Samsung "Speaker") label by text
            if ((cd != null && descsLower.any { cd.contains(it) }) ||
                (tx != null && descsLower.any { tx.contains(it) })) return node
        }
        for (i in 0 until node.childCount) {
            val r = findByDesc(node.getChild(i), descsLower, pkgs)
            if (r != null) return r
        }
        return null
    }

    private fun clickNodeOrAncestor(node: AccessibilityNodeInfo?): Boolean {
        var n = node
        var hops = 0
        while (n != null && hops < 6) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            n = n.parent
            hops++
        }
        return try { node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false } catch (_: Exception) { false }
    }

    // ── GENERAL APP CONTROL (beyond call screens) — the foundation for voice-driving any app ──
    private fun collectRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        try { rootInActiveWindow?.let { roots.add(it) } } catch (_: Exception) {}
        try { windows?.forEach { w -> try { w.root?.let { roots.add(it) } } catch (_: Exception) {} } } catch (_: Exception) {}
        return roots
    }

    /** Tap the first node whose text/desc/id CONTAINS any key (clicking its clickable ancestor if needed —
     *  VLC's row text lives in a non-clickable child, so we must climb to the clickable row). */
    fun tapByKeys(keys: List<String>, pkgs: List<String> = emptyList()): Boolean {
        val lower = keys.map { it.lowercase() }
        for (root in collectRoots()) {
            val n = findContaining(root, lower, pkgs)
            if (n != null && clickNodeOrAncestor(n)) { logClicked("tapByKeys", n); return true }
        }
        return false
    }

    /** Tap a node whose content-desc EQUALS a key (e.g. the FAB "Play", so we don't hit "Playlists"). */
    fun tapByExactDesc(keys: List<String>, pkgs: List<String> = emptyList()): Boolean {
        val lower = keys.map { it.lowercase() }
        for (root in collectRoots()) {
            val n = findExactDesc(root, lower, pkgs)
            if (n != null && clickNodeOrAncestor(n)) { logClicked("tapExactDesc", n); return true }
        }
        return false
    }

    private fun findContaining(node: AccessibilityNodeInfo?, keysLower: List<String>, pkgs: List<String>): AccessibilityNodeInfo? {
        if (node == null) return null
        if (pkgOk(node, pkgs)) {
            // Match the human-readable TEXT / content-desc only — NOT resource-id (VLC's list container id
            // is "browser_container", which wrongly matched "browse" and opened the first folder).
            val hay = ((node.text ?: "").toString() + "|" + (node.contentDescription ?: "")).lowercase()
            if (keysLower.any { hay.contains(it) }) return node
        }
        for (i in 0 until node.childCount) { val r = findContaining(node.getChild(i), keysLower, pkgs); if (r != null) return r }
        return null
    }

    /** DEBUG: log every on-screen node so a navigation path can be wired (a11y sees what uiautomator can't). */
    fun dumpTree() {
        Log.i(ListenerService.TAG, "=== UI DUMP ===")
        var n = 0
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || n > 170) return
            val t = node.text?.toString() ?: ""
            val cd = node.contentDescription?.toString() ?: ""
            if (t.isNotBlank() || cd.isNotBlank() || node.isClickable || node.isScrollable) {
                Log.i(ListenerService.TAG, "UI d=$depth clk=${node.isClickable} scr=${node.isScrollable} " +
                    "id=${node.viewIdResourceName?.substringAfterLast('/')} t='${t.take(40)}' cd='${cd.take(44)}'")
                n++
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        for (r in collectRoots()) walk(r, 0)
        Log.i(ListenerService.TAG, "=== UI DUMP END ($n) ===")
    }

    private fun findExactDesc(node: AccessibilityNodeInfo?, keysLower: List<String>, pkgs: List<String>): AccessibilityNodeInfo? {
        if (node == null) return null
        if (pkgOk(node, pkgs)) {
            val d = node.contentDescription?.toString()?.lowercase()?.trim()
            if (d != null && keysLower.any { d == it }) return node
        }
        for (i in 0 until node.childCount) { val r = findExactDesc(node.getChild(i), keysLower, pkgs); if (r != null) return r }
        return null
    }

    fun typeText(text: String): Boolean {
        for (r in collectRoots()) {
            val e = firstEditable(r) ?: continue
            return try {
                val args = android.os.Bundle()
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                e.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            } catch (_: Exception) { false }
        }
        return false
    }

    private fun firstEditable(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (n == null) return null
        if (n.isEditable || (n.className?.toString()?.contains("EditText", true) == true)) return n
        for (i in 0 until n.childCount) { val r = firstEditable(n.getChild(i)); if (r != null) return r }
        return null
    }

    private fun scrollForward(pkgs: List<String>): Boolean {
        for (root in collectRoots()) {
            val s = findScrollable(root, pkgs)
            if (s != null && s.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true
        }
        return false
    }

    private fun findScrollable(node: AccessibilityNodeInfo?, pkgs: List<String>): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isScrollable && pkgOk(node, pkgs)) return node
        for (i in 0 until node.childCount) { val r = findScrollable(node.getChild(i), pkgs); if (r != null) return r }
        return null
    }

    /** First clickable row with non-empty text — tapping the first track in an artist folder plays it. */
    private fun firstListRow(node: AccessibilityNodeInfo?, pkgs: List<String>): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isClickable && pkgOk(node, pkgs) && !(node.text?.toString().isNullOrBlank())) return node
        for (i in 0 until node.childCount) { val r = firstListRow(node.getChild(i), pkgs); if (r != null) return r }
        return null
    }

    /**
     * Play an artist from VLC's SD-card music. Path on Les's phone (from his screenshots):
     *   Browse tab → MAC SD Card → Music → <artist folder> → Play.
     * The artist list is long + alphabetical, so we scroll until the folder shows, then play. Each step
     * waits for its screen to render; every step is logged so a miss is diagnosable.
     */
    private val VLC = listOf("org.videolan.vlc")
    fun playInVlc(query: String) {
        if (query.isBlank()) return
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        Log.i(ListenerService.TAG, "VLC nav start for '$query'")
        // VLC opens to the Browse root. Path: MAC SD Card → Music → <artist> → Play. Each level is a
        // scroll-find (taps when the target scrolls into view), which also absorbs slow SD-card loads.
        h.postDelayed({
            val sd = tapByKeys(listOf("mac sd card", "sd card"), VLC); Log.i(ListenerService.TAG, "VLC MAC SD Card=$sd")
            h.postDelayed({
                scrollFindTap("music", h, 0, "Music") {
                    h.postDelayed({
                        scrollFindTap(query.lowercase(), h, 0, "artist") {
                            h.postDelayed({
                                val played = tapByExactDesc(listOf("play", "play all"), VLC) || tapFirstMedia()
                                Log.i(ListenerService.TAG, "VLC play=$played")
                            }, 1800)
                        }
                    }, 2600)   // Music folder load
                }
            }, 3200)   // SD card "Discovering…" can be slow
        }, 2400)
    }

    /** Scroll a VLC list until a row matching [key] is visible, tap it, then run [onFound]. */
    private fun scrollFindTap(key: String, h: android.os.Handler, tries: Int, label: String, onFound: () -> Unit) {
        if (tapByKeys(listOf(key), VLC)) { Log.i(ListenerService.TAG, "VLC $label '$key' tapped (try $tries)"); onFound(); return }
        if (tries >= 18) { Log.i(ListenerService.TAG, "VLC $label '$key' not found after scrolling"); return }
        scrollForward(VLC)
        h.postDelayed({ scrollFindTap(key, h, tries + 1, label, onFound) }, 650)
    }

    private fun tapFirstMedia(): Boolean {
        for (root in collectRoots()) {
            val row = firstListRow(root, VLC)
            if (row != null && clickNodeOrAncestor(row)) { logClicked("firstMedia", row); return true }
        }
        return false
    }

    companion object {
        @Volatile
        var instance: FridayA11yService? = null

        // Apps Les dictates INTO where "Friday" means his CLI assistant, not the phone. While one of
        // these is in front, the phone suppresses OUTBOUND calls only (answer/decline stay live).
        val DICTATION_APPS = setOf("com.anthropic.claude")

        fun isEnabled(): Boolean = instance != null
    }
}
