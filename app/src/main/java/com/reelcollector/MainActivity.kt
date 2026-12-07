package com.reelcollector

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var intervalE: EditText
    private lateinit var maxE: EditText
    private lateinit var funnyC: CheckBox
    private lateinit var modelE: EditText
    private lateinit var whatE: EditText

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val sv = ScrollView(this)
        val l = LinearLayout(this)
        l.orientation = LinearLayout.VERTICAL
        l.setPadding(40, 80, 40, 40)
        sv.addView(l)

        fun label(t: String) {
            val x = TextView(this); x.text = t; x.textSize = 15f
            x.setPadding(0, 24, 0, 4); l.addView(x)
        }
        fun btn(t: String, a: () -> Unit) {
            val x = Button(this); x.text = t
            x.setOnClickListener { a() }; l.addView(x)
        }

        val title = TextView(this)
        title.text = "Reel Link Collector"; title.textSize = 22f
        l.addView(title)

        status = TextView(this); status.textSize = 16f
        status.setPadding(0, 20, 0, 20); l.addView(status)

        btn("1) Accessibility settings kholo") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        label("Har reel ke beech kitne second rukna hai (2 ya zyada)")
        intervalE = EditText(this)
        intervalE.inputType = InputType.TYPE_CLASS_NUMBER
        intervalE.setText("3"); l.addView(intervalE)

        label("Kitne links collect karne hain (itne par khud ruk jayega)")
        maxE = EditText(this)
        maxE.inputType = InputType.TYPE_CLASS_NUMBER
        maxE.setText("200"); l.addView(maxE)

        funnyC = CheckBox(this)
        funnyC.text = "Sirf funny reels (Gemini se check karwao)"
        l.addView(funnyC)

        btn("Gemini API key ki TXT file chuno") {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            i.addCategory(Intent.CATEGORY_OPENABLE)
            i.type = "text/plain"
            startActivityForResult(i, 77)
        }

        btn("Gemini test karo (key + internet check)") { testGemini() }

        label("Gemini model (default theek hai)")
        modelE = EditText(this)
        modelE.setText(Store.model(this)); l.addView(modelE)

        label("Kaisi reel chahiye (English me)")
        whatE = EditText(this)
        whatE.setText(Store.what(this)); l.addView(whatE)

        btn("2) START (Instagram khulega)") { start() }
        btn("TXT me download karo") { saveTxt() }
        btn("Saare links copy karo") { copyAll() }
        btn("Links share karo") { shareAll() }
        btn("List saaf karo") {
            Store.clear(this); refresh()
        }

        val tip = TextView(this)
        tip.text = "\nTip: Start dabane ke baad Instagram me Reels tab kholo. " +
                "6 second baad khud chalega. Ads (Sponsored) apne aap skip honge. Rokne ke liye screen ka STOP button " +
                "ya Volume Down dabao."
        tip.textSize = 14f; l.addView(tip)

        setContentView(sv)
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == 77 && res == RESULT_OK && data?.data != null) {
            try {
                val k = contentResolver.openInputStream(data.data!!)!!
                    .bufferedReader().use { it.readText() }.trim()
                if (k.isBlank()) toast("File khali hai")
                else { Store.setKey(this, k); toast("API key save ho gayi ✅") }
            } catch (e: Exception) {
                toast("File padh nahi paya: ${e.message}")
            }
        }
    }

    private fun testGemini() {
        val key = Store.key(this)
        if (key.isBlank()) { toast("Pehle API key ki TXT file chuno"); return }
        Store.setCfg(this, modelE.text.toString(), whatE.text.toString())
        val model = Store.model(this)
        toast("Test ho raha hai...")
        Thread {
            var msg: String
            try {
                val body = org.json.JSONObject().put("contents", org.json.JSONArray().put(
                    org.json.JSONObject().put("parts", org.json.JSONArray().put(
                        org.json.JSONObject().put("text", "Reply with exactly one word: OK")))))
                val c = java.net.URL(
                    "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
                ).openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"
                c.connectTimeout = 15000; c.readTimeout = 30000; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("x-goog-api-key", key)
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = c.responseCode
                msg = if (code == 200) "✅ Sab theek hai! Model: $model"
                else {
                    val eb = try { c.errorStream?.bufferedReader()?.readText() ?: "" } catch (e: Exception) { "" }
                    val em = try {
                        org.json.JSONObject(eb).optJSONObject("error")?.optString("message") ?: eb
                    } catch (e: Exception) { eb }
                    "❌ HTTP $code\n" + em.take(300)
                }
                c.disconnect()
            } catch (e: Exception) {
                msg = "❌ Internet/network error: " + e.message
            }
            runOnUiThread {
                android.app.AlertDialog.Builder(this).setTitle("Gemini test").setMessage(msg)
                    .setPositiveButton("OK", null).show()
            }
        }.start()
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun serviceOn(): Boolean {
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        return s != null && s.contains(packageName)
    }

    private fun refresh() {
        status.text = "Service: " + (if (serviceOn()) "ON ✅" else "OFF ❌ (pehle step 1)") +
                "\nSave hue links: " + Store.all(this).size +
                "\nGemini key: " + (if (Store.key(this).isBlank()) "nahi hai" else "save hai ✅")
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun start() {
        val inst = ReelService.instance
        if (inst == null) {
            toast("Pehle Accessibility me service ON karo")
            return
        }
        val sec = intervalE.text.toString().toIntOrNull() ?: 3
        val max = maxE.text.toString().toIntOrNull() ?: 200
        if (funnyC.isChecked && Store.key(this).isBlank()) {
            toast("Pehle API key ki TXT file chuno")
            return
        }
        Store.setCfg(this, modelE.text.toString(), whatE.text.toString())
        inst.startCollecting(sec, max, funnyC.isChecked)
        val i = packageManager.getLaunchIntentForPackage(ReelService.IG)
        if (i == null) toast("Instagram app nahi mila")
        else startActivity(i)
    }

    private fun saveTxt() {
        val list = Store.all(this)
        if (list.isEmpty()) {
            toast("Abhi koi link save nahi hai")
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "reel_links_$stamp.txt"
        val text = list.joinToString("\n")
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues()
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name)
                cv.put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)!!
                contentResolver.openOutputStream(uri)!!.use { it.write(text.toByteArray()) }
                toast("Downloads folder me save hua: $name (${list.size} links)")
            } else {
                val f = File(getExternalFilesDir(null), name)
                f.writeText(text)
                toast("Save hua: ${f.path}")
            }
        } catch (e: Exception) {
            toast("Save nahi hua: ${e.message}")
        }
    }

    private fun copyAll() {
        val t = Store.all(this).joinToString("\n")
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("links", t))
        toast("${Store.all(this).size} links copy ho gaye")
    }

    private fun shareAll() {
        val i = Intent(Intent.ACTION_SEND)
        i.type = "text/plain"
        i.putExtra(Intent.EXTRA_TEXT, Store.all(this).joinToString("\n"))
        startActivity(Intent.createChooser(i, "Links bhejo"))
    }
}
