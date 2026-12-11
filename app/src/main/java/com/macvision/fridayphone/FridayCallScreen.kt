package com.macvision.fridayphone

import android.telecom.Call
import android.telecom.CallScreeningService
import android.util.Log

/**
 * Android's official call-screening service. Its ONLY job here is to capture the REAL incoming phone
 * number and hand it to SpamGuard — because the ring-screen scrape (FridayA11yService.scanRingScreen)
 * often CAN'T see a number: a saved contact shows a NAME on the incoming screen, not digits, so the
 * old number-based contact lookup got nothing and a known caller (e.g. a saved brother, or JARVIS's
 * Twilio line) was mislabeled "not in your contacts."
 *
 * This reads the number, stamps the time, stashes it on ListenerService, and ALLOWS the call through
 * unchanged. It never rejects or silences — the existing confirm-first voice flow still decides.
 *
 * Requires the app to hold RoleManager.ROLE_CALL_SCREENING (requested in MainActivity). If the role is
 * not granted, this simply never fires and the app falls back to the ring-screen scrape — no regression.
 */
class FridayCallScreen : CallScreeningService() {
    override fun onScreenCall(callDetails: Call.Details) {
        try {
            val num = callDetails.handle?.schemeSpecificPart?.trim()
            if (!num.isNullOrBlank() && num.any { it.isDigit() }) {
                ListenerService.lastRealIncomingNumber = num
                ListenerService.lastRealIncomingNumberMs = System.currentTimeMillis()
                Log.i(ListenerService.TAG, "CallScreen: real number captured -> ${SpamGuard.last10(num)}")
            }
        } catch (e: Exception) {
            Log.w(ListenerService.TAG, "CallScreen: ${e.message}")
        }
        // Read-only: let the call ring through exactly as normal.
        try { respondToCall(callDetails, CallResponse.Builder().build()) } catch (_: Exception) {}
    }
}
