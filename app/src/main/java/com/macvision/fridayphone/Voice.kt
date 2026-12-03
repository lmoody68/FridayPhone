package com.macvision.fridayphone

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * Friday's mouth. A single on-device TextToSpeech engine that speaks a short confirmation when a
 * call action fires ("Connecting now, sir." / "Call disconnected, sir." / "Sending to voicemail,
 * sir."). British English, a female voice where the device has one.
 *
 * The device default engine on this A15 is Samsung TTS, which REFUSES to bind to a third-party app
 * ("not allowed to bind to private engine [-4]"), so we ask for Google TTS explicitly and fall back
 * to the default only if Google is unavailable. Anything spoken before the engine is ready is queued.
 */
object Voice {

    private const val GOOGLE_TTS = "com.google.android.tts"

    private var tts: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile private var appCtx: Context? = null
    private val pending = ArrayList<String>()

    // Audio focus — PAUSE the music while Friday talks, RESUME when she's done (Les, 2026-12-03: in the car her
    // voice and the music played over each other). Requesting GAIN_TRANSIENT focus is what actually pauses other
    // apps; the USAGE_ASSISTANT audio-attrs alone never did.
    private var focusRequest: AudioFocusRequest? = null
    private val focusListener = AudioManager.OnAudioFocusChangeListener { }  // no-op; we only need the grab/release

    // Half-duplex ("one mouth"): while Friday is speaking — plus a short tail for the speaker echo to
    // die — the listener must ignore the mic, or she hears her own confirmation ("…say Friday stop to
    // cancel") and acts on it. isSpeaking() is checked at the top of ListenerService.scan().
    private const val ECHO_TAIL_MS = 900L
    @Volatile private var speakingNow = false
    @Volatile private var quietUntil = 0L

    fun isSpeaking(): Boolean = speakingNow || SystemClock.elapsedRealtime() < quietUntil

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        if (tts != null) return
        initWith(ctx.applicationContext, GOOGLE_TTS)
    }

    private fun initWith(appCtx: Context, engine: String?) {
        val listener = TextToSpeech.OnInitListener { status ->
            if (status == TextToSpeech.SUCCESS) {
                configure()
                ready = true
                synchronized(pending) { pending.forEach { utter(it) }; pending.clear() }
                Log.i(ListenerService.TAG, "Friday voice ready (engine=${engine ?: "default"})")
            } else {
                Log.w(ListenerService.TAG, "TTS init failed ($status) engine=${engine ?: "default"}")
                if (engine != null) {                       // Google unavailable → try the device default once
                    try { tts?.shutdown() } catch (_: Exception) {}
                    tts = null
                    initWith(appCtx, null)
                }
            }
        }
        tts = if (engine != null) TextToSpeech(appCtx, listener, engine) else TextToSpeech(appCtx, listener)
    }

    private fun configure() {
        val t = tts ?: return
        try {
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) { speakingNow = true }
                override fun onDone(id: String?) { speakingNow = false; quietUntil = SystemClock.elapsedRealtime() + ECHO_TAIL_MS; abandonFocus() }
                @Deprecated("deprecated base") override fun onError(id: String?) { speakingNow = false; quietUntil = SystemClock.elapsedRealtime() + ECHO_TAIL_MS; abandonFocus() }
                override fun onError(id: String?, code: Int) { speakingNow = false; quietUntil = SystemClock.elapsedRealtime() + ECHO_TAIL_MS; abandonFocus() }
            })
        } catch (_: Exception) {}
        try { t.language = Locale.UK } catch (_: Exception) {}
        try {
            t.setAudioAttributes(
                AudioAttributes.Builder()
                    // Les (2026-11-29): during a RING, USAGE_MEDIA was still routed to the EARPIECE (he had to
                    // hold the phone to his ear to hear "who's calling"). USAGE_ALARM is ALWAYS sent to the
                    // loudspeaker, is never routed to the earpiece, and is not ducked under the ringtone — so
                    // Friday's readout cuts through loud and clear, on the speaker, every time she talks.
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
        } catch (_: Exception) {}
        try {
            val v = t.voices?.firstOrNull {
                (it.locale?.language == "en") &&
                    (it.name?.contains("gb", true) == true) &&
                    (it.name?.contains("female", true) == true || it.name?.contains("fml", true) == true)
            }
            if (v != null) t.voice = v
        } catch (_: Exception) {}
    }

    fun say(text: String) {
        if (!ready) { synchronized(pending) { pending.add(text) }; return }
        utter(text)
    }

    // Les's rule (2026-11-29): whenever Friday TALKS she must come out the LOUDSPEAKER, not the muffled
    // earpiece — including the "who's calling?" readout during a ring. Route media to the built-in speaker
    // and force speakerphone on right before each utterance. (MODIFY_AUDIO_SETTINGS is held.)
    fun forceSpeaker() {
        val am = appCtx?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return
        try {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                am.availableCommunicationDevices
                    .firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { am.setCommunicationDevice(it) }
            }
            @Suppress("DEPRECATION") am.isSpeakerphoneOn = true
        } catch (_: Exception) {}
    }

    private fun utter(text: String) {
        speakingNow = true   // close the gap before onStart fires so scan() ignores the very first word
        quietUntil = SystemClock.elapsedRealtime() + 2500L
        // CAR MODE (Les, 2026-12-01): when the phone is on Bluetooth audio (the car), Friday speaks THROUGH
        // the car over A2DP media instead of the phone's loudspeaker — otherwise USAGE_ALARM + speakerphone
        // override Bluetooth and she only comes out the phone. No SCO is used, so there's no ~13-26s drop.
        val onBt = btAudioConnected()
        try { tts?.setAudioAttributes(if (onBt) ASSISTANT_ATTRS else ALARM_ATTRS) } catch (_: Exception) {}
        if (!onBt) forceSpeaker()   // only force the phone loudspeaker when NOT on car Bluetooth
        requestFocus()   // Les, 2026-12-03: grab TRANSIENT audio focus so the music PAUSES before she speaks
        try { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "friday") } catch (_: Exception) { speakingNow = false; abandonFocus() }
    }

    // Pause OTHER audio (music) while Friday talks, then release so it resumes. AUDIOFOCUS_GAIN_TRANSIENT asks
    // well-behaved apps to PAUSE (not just duck) — exactly what Les wants: hear only Friday, music back when done.
    // Requested as USAGE_ASSISTANT (the correct "an assistant is speaking" signal) regardless of how this
    // utterance is ROUTED (ALARM on the phone speaker / ASSISTANT on car Bluetooth).
    private fun requestFocus() {
        val am = appCtx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(ASSISTANT_ATTRS)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            }
        } catch (_: Exception) {}
    }

    private fun abandonFocus() {
        val am = appCtx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusListener)
            }
        } catch (_: Exception) {}
    }

    // Is a Bluetooth audio OUTPUT (car head-unit / BT speaker / earbuds) currently connected? Uses the
    // audio-device list, so it needs no BLUETOOTH_CONNECT permission. Public so CallController can ask the
    // same question (in the car, a CALL must stay on the car's hands-free — don't grab the phone speaker).
    fun btAudioConnected(): Boolean {
        val am = appCtx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return try {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Exception) { false }
    }

    // USAGE_ALARM = always the phone loudspeaker, never the earpiece (Les's rule for non-car use).
    private val ALARM_ATTRS = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    // USAGE_ASSISTANT = routes to Bluetooth media (the car) and ducks the music while Friday talks.
    private val ASSISTANT_ATTRS = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    fun shutdown() {
        try { tts?.stop() } catch (_: Exception) {}
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ready = false
    }
}
