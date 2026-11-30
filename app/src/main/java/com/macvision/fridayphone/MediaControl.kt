package com.macvision.fridayphone

import android.content.Context
import android.media.AudioManager
import android.util.Log
import android.view.KeyEvent

/**
 * Voice control of whatever is playing — "Friday pause / resume / next / previous / volume up / down /
 * stop / mute". Uses Android's standard media-session key events + stream volume, so it drives the ACTIVE
 * media session (VLC, Spotify, YouTube…), not VLC specifically. Fixed phrases → no Whisper needed.
 */
object MediaControl {
    private const val TAG = ListenerService.TAG

    /** Returns a spoken confirmation, "" if handled silently (volume), or null if not a media command. */
    fun handle(ctx: Context, text: String): String? {
        val t = text.lowercase()
        return when {
            t.contains("volume up") || t.contains("turn it up") || t.contains("turn up") ||
                t.contains("louder") || t.contains("raise the volume") -> { vol(ctx, AudioManager.ADJUST_RAISE); "" }
            t.contains("volume down") || t.contains("turn it down") || t.contains("turn down") ||
                t.contains("quieter") || t.contains("lower the volume") -> { vol(ctx, AudioManager.ADJUST_LOWER); "" }
            t.contains("unmute") -> { vol(ctx, AudioManager.ADJUST_UNMUTE); "" }
            t.contains("mute") -> { vol(ctx, AudioManager.ADJUST_MUTE); "" }
            t.contains("pause") -> { key(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE); "Paused, sir." }
            t.contains("resume") || t.contains("unpause") || t.contains("continue") ||
                t.contains("keep playing") -> { key(ctx, KeyEvent.KEYCODE_MEDIA_PLAY); "Playing, sir." }
            t.contains("next") || t.contains("skip") || t.contains("forward") ->
                { key(ctx, KeyEvent.KEYCODE_MEDIA_NEXT); "Next, sir." }
            t.contains("previous") || t.contains("last song") || t.contains("last track") ||
                t.contains("go back a") || t.contains("back a track") || t.contains("back a song") ->
                { key(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS); "Going back, sir." }
            t.contains("stop the music") || t.contains("stop music") || t.contains("stop playing") ||
                t.contains("stop the song") -> { key(ctx, KeyEvent.KEYCODE_MEDIA_STOP); "Stopped, sir." }
            else -> null
        }
    }

    private fun am(ctx: Context) = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun key(ctx: Context, code: Int) {
        try {
            val a = am(ctx)
            a.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            a.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            Log.i(TAG, "media key $code")
        } catch (e: Exception) { Log.w(TAG, "media key $code: ${e.message}") }
    }

    private fun vol(ctx: Context, dir: Int) {
        try { am(ctx).adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI) }
        catch (e: Exception) { Log.w(TAG, "vol $dir: ${e.message}") }
    }
}
