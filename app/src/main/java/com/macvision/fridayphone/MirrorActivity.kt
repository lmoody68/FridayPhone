package com.macvision.fridayphone

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Full-screen, landscape viewer for the laptop's live screen ("Hey Friday, mirror my laptop").
 *
 * It plays the laptop's MJPEG stream (bridge/screen_mirror.py, reached DIRECTLY over Tailscale) inside a
 * WebView — an <img> tag renders multipart/x-mixed-replace natively, so there's no decoder to write. The
 * page auto-reconnects if the stream drops (laptop asleep / Tailscale blip). View-only: no remote control.
 *
 * Closed by the back button, by tapping the ✕, or by voice ("Friday, stop mirroring") via [instance].
 */
class MirrorActivity : AppCompatActivity() {

    private var web: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        // Stay awake + immersive full-screen while mirroring.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        goImmersive()

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        val w = WebView(this)
        w.setBackgroundColor(Color.BLACK)
        w.settings.apply {
            javaScriptEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        }
        val key = BuildConfig.MIRROR_KEY
        val url = BuildConfig.MIRROR_URL +
            if (key.isNotEmpty()) "?k=" + java.net.URLEncoder.encode(key, "UTF-8") else ""
        w.loadDataWithBaseURL("http://100.84.145.57:8099/", pageHtml(url), "text/html", "utf-8", null)
        web = w
        root.addView(w, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Native ✕ close button (top-right) — always available even if the page is mid-reconnect.
        val close = TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 22f
            setPadding(36, 18, 36, 18)
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            setOnClickListener { finish() }
        }
        root.addView(close, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))

        setContentView(root)
    }

    /** The viewer page: black background, image fit-to-screen, auto-reconnect, a "connecting" notice. */
    private fun pageHtml(stream: String): String {
        val sep = if (stream.contains("?")) "&" else "?"
        return """
            <!doctype html><html><head><meta name="viewport"
              content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
            <style>
              html,body{margin:0;height:100%;background:#000;overflow:hidden}
              #v{position:absolute;inset:0;width:100%;height:100%;object-fit:contain;background:#000}
              #msg{position:absolute;inset:0;display:flex;align-items:center;justify-content:center;
                   color:#9ad;font:600 5vw system-ui,sans-serif;text-align:center;padding:6vw}
            </style></head><body>
              <div id="msg">Connecting to your laptop&hellip;</div>
              <img id="v" src="$stream">
              <script>
                var v=document.getElementById('v'), msg=document.getElementById('msg');
                v.onload=function(){ msg.style.display='none'; };
                v.onerror=function(){
                  msg.textContent='Laptop not reachable. Is it on and connected to Tailscale? Retrying…';
                  msg.style.display='flex';
                  setTimeout(function(){ v.src='$stream${sep}t='+Date.now(); }, 2000);
                };
              </script>
            </body></html>
        """.trimIndent()
    }

    private fun goImmersive() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goImmersive()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        try { web?.loadUrl("about:blank"); web?.destroy() } catch (_: Exception) {}
        web = null
        super.onDestroy()
    }

    companion object {
        @Volatile var instance: MirrorActivity? = null
        /** Voice "stop mirroring" closes the viewer if it's open. Returns true if one was open. */
        fun closeIfOpen(): Boolean {
            val a = instance ?: return false
            a.runOnUiThread { a.finish() }
            return true
        }
    }
}
