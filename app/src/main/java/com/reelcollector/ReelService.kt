package com.reelcollector

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import android.view.Display
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executor
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

class ReelService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ReelService? = null
        const val IG = "com.instagram.android"
    }

    private val h = Handler(Looper.getMainLooper())
    private var running = false
    private var intervalMs = 2000L
    private var maxLinks = 200
    private var added = 0
    private var bad = 0
    private var misses = 0
    private var lastId: String? = null
    private var overlay: Button? = null
    private var info: TextView? = null
    private var adsSkipped = 0
    private var adStreak = 0
    private var funnyOnly = false
    private var shotFail = 0
    private var status = ""
    private var shotErr = ""
    private var apiErr = 0
    private var funnySkipped = 0

    private val idRegex =
        Regex("instagram\\.com/(?:[A-Za-z0-9_.]+/)?(?:reels?|p)/([A-Za-z0-9_-]+)")

    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        stopCollecting("Service band ho gayi")
        instance = null
        return super.onUnbind(intent)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (running && event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
            event.action == KeyEvent.ACTION_DOWN
        ) {
            stopCollecting("Volume Down se roka")
            return true
        }
        return false
    }

    fun startCollecting(intervalSec: Int, max: Int, funny: Boolean = false) {
        funnyOnly = funny
        funnySkipped = 0; shotFail = 0; apiErr = 0
        intervalMs = intervalSec.coerceAtLeast(1) * 1000L
        maxLinks = max.coerceAtLeast(1)
        added = 0; bad = 0; misses = 0; lastId = null
        adsSkipped = 0; adStreak = 0; status = ""
        running = true
        showOverlay()
        showInfo()
        setInfo()
        setOverlayText("STOP (6 sec me shuru)")
        h.removeCallbacksAndMessages(null)
        h.postDelayed({ step() }, 6000)
    }

    fun stopCollecting(reason: String) {
        if (running) Toast.makeText(this, "Ruka: $reason ($added naye links)", Toast.LENGTH_LONG).show()
        running = false
        h.removeCallbacksAndMessages(null)
        hideOverlay()
        hideInfo()
    }

    private fun fail(reason: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("debug", dump()))
        } catch (e: Exception) { }
        stopCollecting("$reason - debug text clipboard me hai")
    }

    // condition sach hone tak ruko (har 250ms check), timeout par no() chalao
    private fun waitFor(timeout: Long, cond: () -> Boolean, ok: () -> Unit, no: () -> Unit) {
        val t0 = System.currentTimeMillis()
        fun poll() {
            if (!running) return
            if (cond()) { ok(); return }
            if (System.currentTimeMillis() - t0 > timeout) { no(); return }
            h.postDelayed({ poll() }, 250)
        }
        poll()
    }

    // ================= ORDER =================
    // Share -> (Copy link dikhe) -> Copy link -> (naya link aaye) -> Back
    // -> (share list band dikhe) -> Scroll -> wait -> Share ...

    // 1) Share dabao
    private fun step() {
        if (!running) return
        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() != IG) {
            misses++
            if (misses > 10) { stopCollecting("Instagram screen nahi mili"); return }
            h.postDelayed({ step() }, 1000)
            return
        }
        misses = 0
        // pichhli share list khuli reh gayi ho to pehle Back
        if (find { isCopy(it) } != null) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            h.postDelayed({ step() }, 1200)
            return
        }
        // Ad (Sponsored) reel ho to link copy kiye bina seedha skip
        if (isAd()) {
            adsSkipped++; adStreak++
            setInfo()
            if (adStreak > 6) { fail("Ads hi ads aa rahe hain"); return }
            swipe()
            h.postDelayed({ step() }, intervalMs + 600)
            return
        }
        adStreak = 0
        if (funnyOnly) {
            geminiCheck { funny ->
                if (!running) return@geminiCheck
                if (funny) doShare() else {
                    funnySkipped++
                    setInfo()
                    finishSkip()
                }
            }
            return
        }
        doShare()
    }

    private fun finishSkip() {
        if (!running) return
        swipe()
        h.postDelayed({ step() }, intervalMs + 600)
    }

    private fun doShare() {
        if (!running) return
        val share = find { isShare(it) }
        if (share == null) {
            bad++
            if (bad >= 6) { fail("Share button nahi mila (Reels screen par ho?)"); return }
            h.postDelayed({ doShare() }, 1200)
            return
        }
        if (!clickUp(share)) tapNode(share)
        // Copy link dikhne tak ruko (dheeme phone par zyada time lagta hai)
        waitFor(6000, { find { isCopy(it) } != null },
            { h.postDelayed({ tryCopy() }, 600) },
            {
                bad++
                if (bad >= 6) fail("Share list khul nahi rahi") else doShare()
            })
    }

    // 2) Copy link dabao
    private fun tryCopy() {
        if (!running) return
        val copy = find { isCopy(it) }
        if (copy == null) {
            fail("Copy link button nahi mila")
            return
        }
        if (!clickUp(copy)) tapNode(copy)
        h.postDelayed({ afterCopy(0) }, 1000)
    }

    // 3) naya link save karo, phir Back
    private fun afterCopy(attempt: Int) {
        if (!running) return
        readClipboard { text ->
            if (running) {
                val m = if (text != null) idRegex.find(text) else null
                val id = m?.groupValues?.get(1)
                // link nahi mila ya purana hi hai: thoda aur ruk ke dobara padho
                if ((m == null || id == lastId) && attempt < 2) {
                    h.postDelayed({ afterCopy(attempt + 1) }, 900)
                } else {
                    if (m == null || id == null) {
                        bad++
                    } else {
                        val link = "https://www.instagram.com/reel/$id/"
                        if (Store.add(this, link)) { added++; bad = 0 } else bad++
                        lastId = id
                    }
                    setOverlayText("STOP  •  $added links")
                    setInfo()
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    h.postDelayed({ closeAndScroll() }, 300)
                }
            }
        }
    }

    // 4) list band hone tak ruko (zarurat ho to Back dobara), phir scroll
    private fun closeAndScroll() {
        val t0 = System.currentTimeMillis()
        var backs = 1
        fun poll() {
            if (!running) return
            val share = find { isShare(it) } != null
            val copy = find { isCopy(it) } != null
            if (share && !copy) {
                h.postDelayed({ finishReel() }, 500)
                return
            }
            val el = System.currentTimeMillis() - t0
            if (el > 9000) { fail("Share list band nahi hui"); return }
            if (copy && el > backs * 2500L) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                backs++
            }
            h.postDelayed({ poll() }, 300)
        }
        poll()
    }

    // 5) Scroll, phir agli reel ke liye wait
    private fun finishReel() {
        if (!running) return
        if (added >= maxLinks) { stopCollecting("Target pura ho gaya"); return }
        if (bad >= 6) { fail("Links nahi ban rahe ya sab repeat"); return }
        swipe()
        h.postDelayed({ step() }, intervalMs + 600)
    }

    // ---------- clipboard ----------
    private fun clipText(): String? = try {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
    } catch (e: Exception) { null }

    private fun readClipboard(done: (String?) -> Unit) {
        val t = clipText()
        if (t != null && idRegex.containsMatchIn(t)) { done(t); return }
        val v = View(this)
        val lp = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        try { wm.addView(v, lp) } catch (e: Exception) { done(t); return }
        h.postDelayed({
            val t2 = clipText()
            try { wm.removeView(v) } catch (e: Exception) { }
            done(t2 ?: t)
        }, 300)
    }

    // ---------- gestures ----------
    // lamba aur dheema swipe: neeche se upar lagbhag poori screen
    private fun swipe() {
        val w = resources.displayMetrics.widthPixels
        val hh = resources.displayMetrics.heightPixels
        val p = Path()
        p.moveTo(w * 0.5f, hh * 0.85f)
        p.lineTo(w * 0.5f, hh * 0.15f)
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, 450)).build()
        val cb = object : AccessibilityService.GestureResultCallback() {
            override fun onCancelled(gestureDescription: GestureDescription?) {
                scrollByAction()
            }
        }
        dispatchGesture(g, cb, null)
    }

    // gesture cancel ho jaye to Android ke scroll command se koshish
    private fun scrollByAction() {
        if (!running) return
        val root = rootInActiveWindow ?: return
        val hh = resources.displayMetrics.heightPixels
        val n = walk(root) { x ->
            val r = Rect()
            x.getBoundsInScreen(r)
            x.isScrollable && r.height() > hh * 0.5
        }
        n?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    }

    private fun tapNode(n: AccessibilityNodeInfo) {
        val r = Rect()
        n.getBoundsInScreen(r)
        val p = Path()
        p.moveTo(r.centerX().toFloat(), r.centerY().toFloat())
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, 60)).build()
        dispatchGesture(g, null, null)
    }

    // ---------- screen helpers ----------
    private fun find(f: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        if (root.packageName?.toString() != IG) return null
        return walk(root, f)
    }

    private fun walk(n: AccessibilityNodeInfo?, f: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (n == null) return null
        if (f(n)) return n
        for (i in 0 until n.childCount) {
            val r = walk(n.getChild(i), f)
            if (r != null) return r
        }
        return null
    }

    private fun clickUp(n: AccessibilityNodeInfo?): Boolean {
        var x = n
        var d = 0
        while (x != null && d < 6) {
            if (x.isClickable) return x.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            x = x.parent
            d++
        }
        return false
    }

    private fun isShare(n: AccessibilityNodeInfo): Boolean {
        val d = (n.contentDescription ?: "").toString().lowercase()
        if (d.isEmpty()) return false
        val ok = d == "send post" || d == "share" || d == "send" ||
                d.startsWith("send ") || d.startsWith("share") ||
                d.contains("भेजें") || d.contains("शेयर")
        if (!ok) return false
        val r = Rect()
        n.getBoundsInScreen(r)
        return r.centerX() > resources.displayMetrics.widthPixels / 2
    }

    private fun isCopy(n: AccessibilityNodeInfo): Boolean {
        val t = ((n.text ?: "").toString() + " " + (n.contentDescription ?: "").toString()).lowercase()
        if (t.isBlank()) return false
        return t.contains("copy link") || t.contains("link copy") ||
                (t.contains("लिंक") && t.contains("कॉपी"))
    }

    // ---------- funny filter (Gemini screenshot check) ----------
    @android.annotation.TargetApi(30)
    private fun grabFrame(cb0: (String?) -> Unit) {
        var fin = false
        val cb: (String?) -> Unit = { v -> if (!fin) { fin = true; cb0(v) } }
        h.postDelayed({ if (!fin) { shotErr = "timeout (5s)"; cb(null) } }, 5000)
        if (Build.VERSION.SDK_INT < 30) { shotErr = "Android 11+ chahiye"; cb(null); return }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, Executor { r -> h.post(r) },
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                        var b64: String? = null
                        try {
                            val hb = r.hardwareBuffer
                            val hw = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                            val sw = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            hb.close()
                            if (sw != null) {
                                val w = 480
                                val hh = sw.height * w / sw.width
                                val sm = Bitmap.createScaledBitmap(sw, w, hh, true)
                                val bo = ByteArrayOutputStream()
                                sm.compress(Bitmap.CompressFormat.JPEG, 70, bo)
                                b64 = Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
                            }
                        } catch (e: Exception) { shotErr = "bitmap: " + (e.message ?: "") }
                        if (b64 == null && shotErr.isEmpty()) shotErr = "khali image"
                        cb(b64)
                    }

                    override fun onFailure(errorCode: Int) { shotErr = "code $errorCode"; cb(null) }
                })
        } catch (e: Exception) { shotErr = e.javaClass.simpleName + ": " + (e.message ?: ""); cb(null) }
    }

    // reel ke alag-alag palon ke n screenshots
    private fun grabFrames(n: Int, gapMs: Long, acc: MutableList<String>, fails: Int = 0, done: (List<String>) -> Unit) {
        if (!running) return
        grabFrame { f ->
            if (!running) return@grabFrame
            val nf = if (f != null) { acc.add(f); 0 } else fails + 1
            if (acc.size >= n || nf >= 2) done(acc)
            else h.postDelayed({ grabFrames(n, gapMs, acc, nf, done) }, gapMs)
        }
    }

    // returns (yes?, error) -- network alag thread par
    private fun askGemini(frames: List<String>, done: (Boolean?, String?) -> Unit) {
        val key = Store.key(this)
        val what = Store.what(this)
        // pehla model aapka chuna hua, baaki backup (busy hone par khud badal jayega)
        val models = listOf(Store.model(this), "gemini-2.5-flash-lite", "gemini-2.5-flash", "gemini-3.5-flash-lite")
            .filter { it.isNotBlank() }.distinct()
        Thread {
            var yes: Boolean? = null
            var err: String? = null
            val parts = JSONArray()
            parts.put(JSONObject().put("text",
                "These are ${frames.size} screenshots taken a moment apart from one Instagram Reel. " +
                "Ignore any overlay text like 'Links', 'Ads skip', 'STOP'. " +
                "Is this reel $what? Answer with exactly one word: YES or NO."))
            for (f in frames) {
                parts.put(JSONObject().put("inline_data",
                    JSONObject().put("mime_type", "image/jpeg").put("data", f)))
            }
            val body = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                .put("generationConfig", JSONObject().put("temperature", 0))
            for ((i, model) in models.withIndex()) {
                var retry = false
                try {
                    val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                    val c = url.openConnection() as HttpURLConnection
                    c.requestMethod = "POST"
                    c.connectTimeout = 15000
                    c.readTimeout = 30000
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.setRequestProperty("x-goog-api-key", key)
                    c.outputStream.use { it.write(body.toString().toByteArray()) }
                    val code = c.responseCode
                    if (code == 200) {
                        val txt = c.inputStream.bufferedReader().readText()
                        val cand = JSONObject(txt).optJSONArray("candidates")
                        val out = cand?.optJSONObject(0)?.optJSONObject("content")
                            ?.optJSONArray("parts")?.optJSONObject(0)?.optString("text") ?: ""
                        // blocked / khali jawab = funny nahi maano
                        yes = out.trim().uppercase().startsWith("YES")
                        err = null
                    } else {
                        val eb = try {
                            c.errorStream?.bufferedReader()?.readText() ?: ""
                        } catch (e: Exception) { "" }
                        val em = try {
                            JSONObject(eb).optJSONObject("error")?.optString("message") ?: ""
                        } catch (e: Exception) { "" }
                        err = "HTTP $code " + em.take(110)
                        // busy / limit / model nahi mila -> agla model try karo
                        retry = code == 503 || code == 500 || code == 429 || code == 404
                    }
                    c.disconnect()
                } catch (e: Exception) {
                    err = e.message ?: "network error"
                    retry = true
                }
                if (yes != null || !retry || i == models.size - 1) break
                try { Thread.sleep(1000) } catch (e: Exception) { }
            }
            h.post { done(yes, err) }
        }.start()
    }

    private fun geminiCheck(done: (Boolean) -> Unit) {
        if (Store.key(this).isBlank()) { stopCollecting("API key nahi mili"); return }
        setOverlayText("STOP  •  $added links  •  check...")
        status = "Screenshot le raha..."; setInfo()
        shotErr = ""
        grabFrames(3, 900, mutableListOf()) { frames ->
            if (!running) return@grabFrames
            if (frames.isEmpty()) {
                shotFail++
                status = "Screenshot fail: $shotErr"; setInfo()
                if (shotFail >= 3) {
                    stopCollecting("Screenshot nahi ban raha: $shotErr. Accessibility me ऐप ko OFF karke dobara ON karo")
                } else h.postDelayed({ step() }, 1500)
                return@grabFrames
            }
            shotFail = 0
            status = "Gemini se puch raha..."; setInfo()
            askGemini(frames) { yes, err ->
                if (!running) return@askGemini
                setOverlayText("STOP  •  $added links")
                if (yes != null) {
                    apiErr = 0
                    status = if (yes) "Gemini: YES" else "Gemini: NO"
                    setInfo()
                    done(yes); return@askGemini
                }
                apiErr++
                val e = err ?: ""
                status = "Error: ${e.take(70)}"; setInfo()
                when {
                    e.startsWith("HTTP 400") || e.startsWith("HTTP 403") ||
                            e.startsWith("HTTP 401") || e.startsWith("HTTP 404") ->
                        stopCollecting("Gemini error: $e")
                    apiErr >= 8 -> stopCollecting("Gemini se jawab nahi aa raha ($e)")
                    e.startsWith("HTTP 429") || e.startsWith("HTTP 503") || e.startsWith("HTTP 500") ->
                        h.postDelayed({ step() }, 12000)
                    else -> h.postDelayed({ step() }, 4000)
                }
            }
        }
    }

    // ---------- ad detection ----------
    private val adLabels = setOf(
        "sponsored", "ad", "ads", "paid partnership",
        "प्रायोजित", "विज्ञापन", "स्पॉन्सर्ड"
    )
    private val adButtons = setOf(
        "learn more", "shop now", "install now", "install", "sign up",
        "download", "get offer", "book now", "apply now", "order now",
        "और जानें", "अभी खरीदें", "इंस्टॉल करें", "साइन अप करें"
    )

    private fun isAd(): Boolean {
        val root = rootInActiveWindow ?: return false
        if (root.packageName?.toString() != IG) return false
        return walk(root) { n ->
            val t = (n.text ?: "").toString().trim().lowercase()
            val d = (n.contentDescription ?: "").toString().trim().lowercase()
            (t in adLabels || d in adLabels || t.contains("sponsored") || d.contains("sponsored")) ||
                    (n.isClickable && (t in adButtons || d in adButtons))
        } != null
    }

    // ---------- left side info (count + last link) ----------
    private fun showInfo() {
        if (info != null) return
        val tv = TextView(this)
        tv.setBackgroundColor(0xAA000000.toInt())
        tv.setTextColor(0xFFFFFFFF.toInt())
        tv.textSize = 12f
        tv.setPadding(16, 8, 16, 8)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.y = 220
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(tv, lp)
            info = tv
        } catch (e: Exception) { info = null }
    }

    private fun setInfo() {
        val last = lastId?.let { "\nlast: $it" } ?: ""
        val f = if (funnyOnly) "\nNot funny skip: $funnySkipped" else ""
        val st = if (status.isNotEmpty()) "\n$status" else ""
        info?.text = "Links: $added\nAds skip: $adsSkipped$f$last$st"
    }

    private fun hideInfo() {
        val v = info ?: return
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v)
        } catch (e: Exception) { }
        info = null
    }

    private fun dump(): String {
        val sb = StringBuilder()
        var count = 0
        fun rec(x: AccessibilityNodeInfo?) {
            if (x == null || count > 80) return
            val t = (x.text ?: "").toString()
            val c = (x.contentDescription ?: "").toString()
            if (t.isNotEmpty() || c.isNotEmpty()) {
                sb.append("t=").append(t.take(30)).append(" | d=").append(c.take(30))
                    .append(" | click=").append(x.isClickable).append("\n")
                count++
            }
            for (i in 0 until x.childCount) rec(x.getChild(i))
        }
        rec(rootInActiveWindow)
        return sb.toString()
    }

    // ---------- floating STOP button ----------
    private fun showOverlay() {
        if (overlay != null) return
        val b = Button(this)
        b.setOnClickListener { stopCollecting("Stop dabaya") }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.END
        lp.y = 220
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(b, lp)
            overlay = b
        } catch (e: Exception) { overlay = null }
    }

    private fun setOverlayText(t: String) { overlay?.text = t }

    private fun hideOverlay() {
        val b = overlay ?: return
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(b)
        } catch (e: Exception) { }
        overlay = null
    }
}
