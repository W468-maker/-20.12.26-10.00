package com.example.voiceteacher

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

class MainActivity : Activity() {

    companion object {
        const val DEFAULT_MODEL = "gemini-live-1"
        const val DEFAULT_VOICE = "Aoede"
        val SILENCE_OPTIONS = intArrayOf(800, 1500, 2500)
        const val IDLE_LIMIT_MS = 120_000L   // ניתוק אוטומטי אחרי שתי דקות בלי דיבור
        const val DEFAULT_PIN = "1234"

        val DEFAULT_PROMPT = Memory.PERSONA
    }

    private class Line(val role: String, val text: StringBuilder)

    private lateinit var prefs: SharedPreferences
    private lateinit var audioManager: AudioManager
    private lateinit var statusView: TextView
    private lateinit var transcriptView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var mainBtn: Button
    private lateinit var wordView: TextView
    private lateinit var db: Db
    private lateinit var rootView: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var progressBtnV: Button
    private lateinit var settingsBtnV: Button

    private val idleHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastUserSpeech = 0L
    private val idleCheck = object : Runnable {
        override fun run() {
            if (!active) return
            if (System.currentTimeMillis() - lastUserSpeech > IDLE_LIMIT_MS) {
                stopConversation("השיחה נסגרה כי לא נשמע דיבור")
            } else {
                idleHandler.postDelayed(this, 15_000L)
            }
        }
    }

    private var lessonId = 0L
    private var lessonStart = 0L

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            runOnUiThread { if (active) stopConversation("השיחה הופסקה (שיחת טלפון או אפליקציה אחרת השתמשו באודיו)") }
        }
    }

    private var client: LiveClient? = null
    private var mic: MicStreamer? = null
    private var player: SpeechPlayer? = null
    private var active = false
    private var pendingResume = false

    private var savedHandle: String? = null
    private var savedHandleTime = 0L

    private val lines = ArrayList<Line>()
    private var breakNext = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("voice_teacher", Context.MODE_PRIVATE)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        db = Db(this)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(16))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.WHITE)
        }

        val title = TextView(this).apply {
            text = "מורה לאנגלית"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.BLACK)
        }
        root.addView(title)

        statusView = TextView(this).apply {
            text = "לחץ על התחל שיחה כדי להתחיל. מומלץ להשתמש באוזניות."
            textSize = 16f
            setTextColor(0xFF444444.toInt())
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(statusView)

        wordView = TextView(this).apply {
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(0xFF1A5FB4.toInt())
            textDirection = View.TEXT_DIRECTION_LTR
            setPadding(0, dp(12), 0, dp(12))
            visibility = View.GONE
        }
        root.addView(wordView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        transcriptView = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.BLACK)
            hint = "התמלול יופיע כאן"
            textDirection = View.TEXT_DIRECTION_LTR
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        scroll = ScrollView(this).apply {
            setBackgroundColor(0xFFF2F2F2.toInt())
            addView(
                transcriptView,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        mainBtn = Button(this).apply { textSize = 18f }
        val settingsBtn = Button(this).apply { text = "הגדרות" }
        val progressBtn = Button(this).apply { text = "התקדמות" }
        row.addView(mainBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f))
        row.addView(progressBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f))
        row.addView(settingsBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row)

        rootView = root
        titleView = title
        progressBtnV = progressBtn
        settingsBtnV = settingsBtn

        setContentView(root)

        mainBtn.setOnClickListener {
            if (active) {
                stopConversation()
            } else {
                // כל לחיצה פותחת שיחה חדשה (עם מצב רוח חדש)
                lines.clear()
                savedHandle = null
                lessonId = 0L
                breakNext = false
                renderTranscript()
                beginConversation(false)
            }
        }
        settingsBtn.setOnClickListener { showSettings() }
        progressBtn.setOnClickListener { showProgress() }
        mainBtn.setOnLongClickListener {
            if (!active && kidMode()) {
                askPin { showSettings() }
                true
            } else false
        }
        applyKidMode()

        updateButtons()
    }

    override fun onDestroy() {
        stopConversation()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                beginConversation(pendingResume)
            } else {
                Toast.makeText(this, "בלי הרשאת מיקרופון אי אפשר לשוחח", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------- מצב שיחה בלבד ----------

    private fun kidMode() = prefs.getBoolean("kid", false)

    private fun applyKidMode() {
        val kid = kidMode()
        val vis = if (kid) View.GONE else View.VISIBLE
        titleView.visibility = vis
        progressBtnV.visibility = vis
        settingsBtnV.visibility = vis
        applyTranscriptVisibility()
        if (kid) {
            scroll.visibility = View.GONE
            wordView.visibility = View.GONE
            rootView.gravity = Gravity.CENTER
            rootView.setBackgroundColor(0xFF1E2A38.toInt())
            statusView.setTextColor(Color.WHITE)
            statusView.gravity = Gravity.CENTER
            statusView.textSize = 20f
            mainBtn.textSize = 28f
            mainBtn.minHeight = dp(160)
        } else {
            rootView.gravity = Gravity.NO_GRAVITY
            rootView.setBackgroundColor(Color.WHITE)
            statusView.setTextColor(0xFF444444.toInt())
            statusView.gravity = Gravity.NO_GRAVITY
            statusView.textSize = 16f
            mainBtn.textSize = 18f
            mainBtn.minHeight = 0
        }
    }

    private fun askPin(onOk: () -> Unit) {
        val et = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "קוד"
        }
        AlertDialog.Builder(this)
            .setTitle("הגדרות")
            .setView(et)
            .setPositiveButton("אישור") { _, _ ->
                val pin = prefs.getString("pin", DEFAULT_PIN) ?: DEFAULT_PIN
                if (et.text.toString().trim() == pin) onOk()
                else Toast.makeText(this, "קוד שגוי", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("ביטול", null)
            .show()
    }

    // ---------- סגנון ומעקב מילים ----------

    private fun teacherName() = (prefs.getString("tname", "Emma") ?: "Emma").ifBlank { "Emma" }

    private fun currentStyle() = Memory.Style(
        name = teacherName(),
        slang = prefs.getInt("slang", 1).coerceIn(0, 2),
        mood = prefs.getInt("mood", -1),
        pace = prefs.getInt("pace", 1).coerceIn(0, 2),
        correction = prefs.getInt("corr", 1).coerceIn(0, 2),
        notes = prefs.getString("styleNotes", "") ?: ""
    )

    /** מצב רוח קבוע לפי ההגדרה, או אקראי (שונה מהשיחה הקודמת). */
    private fun pickMood(style: Memory.Style): Int {
        if (style.mood in Memory.MOODS_EN.indices) return style.mood
        val last = prefs.getInt("lastMood", -1)
        val pick = Memory.MOODS_EN.indices.filter { it != last }.random()
        prefs.edit().putInt("lastMood", pick).apply()
        return pick
    }

    private val turnLock = Any()
    private val turnUser = StringBuilder()
    private val turnModel = StringBuilder()

    /** סופר בסוף כל תור כמה פעמים המורה והתלמידה אמרו כל מילה שנלמדה. */
    private fun flushTurnCounts() {
        val (u, m) = synchronized(turnLock) {
            val pair = Pair(turnUser.toString(), turnModel.toString())
            turnUser.setLength(0)
            turnModel.setLength(0)
            pair
        }
        if (u.isBlank() && m.isBlank()) return
        try {
            for (w in db.allWords()) {
                val tc = Db.countOccurrences(m, w)
                val sc = Db.countOccurrences(u, w)
                if (tc > 0 || sc > 0) db.addCounts(w, tc, sc)
            }
        } catch (_: Exception) {
        }
    }

    // ---------- שיחה ----------

    private fun canResume(): Boolean {
        val h = savedHandle
        return h != null && lines.isNotEmpty() &&
            System.currentTimeMillis() - savedHandleTime < 50L * 60L * 1000L
    }

    private fun hasExternalAudio(): Boolean {
        return try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun beginConversation(resume: Boolean) {
        if (active) return
        val key = (prefs.getString("key", "") ?: "").trim()
        if (key.isEmpty()) {
            Toast.makeText(this, "קודם צריך להזין מפתח API בהגדרות", Toast.LENGTH_LONG).show()
            showSettings()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingResume = resume
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }

        // עם אוזניות: פלט באיכות מדיה (A2DP) ומיקרופון של הטלפון, בלי ביטול הד.
        // בלי אוזניות: מצב שיחה עם ביטול הד, והמיקרופון מושתק בזמן שהמורה מדברת.
        val speaker = !hasExternalAudio()
        if (speaker) {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            audioManager.isSpeakerphoneOn = true
        } else {
            audioManager.mode = AudioManager.MODE_NORMAL
            audioManager.isSpeakerphoneOn = false
        }
        @Suppress("DEPRECATION")
        audioManager.requestAudioFocus(
            focusListener,
            if (speaker) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN
        )
        startKeepAlive()

        if (!resume || lessonId == 0L) lessonId = db.startLesson()
        lessonStart = System.currentTimeMillis()

        val p = SpeechPlayer(speaker)
        p.start()
        player = p

        val model = (prefs.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL).ifBlank { DEFAULT_MODEL }
        val voice = prefs.getString("voice", DEFAULT_VOICE) ?: DEFAULT_VOICE
        val silence = SILENCE_OPTIONS[prefs.getInt("patience", 1).coerceIn(0, 2)]
        val basePrompt = (prefs.getString("prompt", null) ?: DEFAULT_PROMPT).ifBlank { DEFAULT_PROMPT }
        val style = currentStyle()
        val moodIdx = pickMood(style)
        val prompt = Memory.build(basePrompt, db, style, moodIdx)

        val c = LiveClient(
            key, model, voice, silence, prompt,
            if (resume) savedHandle else null,
            !resume,
            Memory.greeting(db),
            liveListener
        )
        client = c

        val m = MicStreamer(
            if (speaker) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION,
            speaker,
            { chunk -> if (!(speaker && player?.isSpeaking() == true)) c.sendAudio(chunk) },
            { err -> runOnUiThread { stopConversation(err) } }
        )
        mic = m

        active = true
        lastUserSpeech = System.currentTimeMillis()
        idleHandler.removeCallbacks(idleCheck)
        idleHandler.postDelayed(idleCheck, 15_000L)
        statusView.text = "מתחבר…"
        updateButtons()

        m.start()
        if (!active) return
        c.connect()
    }

    private fun stopConversation(status: String = "השיחה הופסקה") {
        if (!active && client == null && mic == null && player == null) return
        idleHandler.removeCallbacks(idleCheck)
        flushTurnCounts()
        val wasActive = active
        active = false
        if (wasActive && lessonId != 0L) {
            val secs = (System.currentTimeMillis() - lessonStart) / 1000L
            try { db.addLessonTime(lessonId, secs, transcriptTail()) } catch (_: Exception) {}
        }
        savedHandle = client?.currentHandle
        savedHandleTime = System.currentTimeMillis()
        client?.stop()
        client = null
        mic?.stop()
        mic = null
        player?.stop()
        player = null
        try {
            audioManager.isSpeakerphoneOn = false
            audioManager.mode = AudioManager.MODE_NORMAL
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusListener)
        } catch (_: Exception) {
        }
        stopKeepAlive()
        statusView.text = status
        updateButtons()
    }

    private fun updateButtons() {
        mainBtn.text = when {
            active -> "סיים שיחה"
            else -> "התחל שיחה"
        }
    }

    private val liveListener = object : LiveClient.Listener {
        override fun onStatus(text: String) {
            runOnUiThread { if (active) statusView.text = text }
        }

        override fun onReady() {
            val fb = client?.usingFallback == true
            runOnUiThread {
                if (active) statusView.text =
                    if (fb) "מקשיבה לך… (מצב בסיסי, צורך יותר)" else "מקשיבה לך… אפשר לדבר באנגלית"
            }
        }

        override fun onAudio(pcm24k: ByteArray) {
            player?.enqueue(pcm24k)
        }

        override fun onInterrupted() {
            player?.interrupt()
        }

        override fun onUserText(text: String) {
            lastUserSpeech = System.currentTimeMillis()
            synchronized(turnLock) { turnUser.append(text) }
            runOnUiThread { addText("You", text) }
        }

        override fun onModelText(text: String) {
            lastUserSpeech = System.currentTimeMillis()
            synchronized(turnLock) { turnModel.append(text) }
            runOnUiThread { addText(teacherName(), text) }
        }

        override fun onTurnComplete() {
            flushTurnCounts()
            runOnUiThread { breakNext = true }
        }

        override fun onFatal(message: String) {
            runOnUiThread { stopConversation(message) }
        }

        override fun onToolCall(name: String, args: JSONObject): JSONObject {
            val ok = JSONObject().put("result", "saved")
            return when (name) {
                "save_word" -> {
                    val w = args.optString("word").trim()
                    val he = args.optString("hebrew").trim()
                    if (w.isEmpty()) {
                        JSONObject().put("error", "word is required")
                    } else {
                        db.saveWord(w, he, args.optString("example"))
                        runOnUiThread { showWord(w, he) }
                        ok
                    }
                }
                "word_review" -> {
                    db.markReview(args.optString("word"), args.optBoolean("remembered", false))
                    ok
                }
                "word_used" -> {
                    db.markUsage(args.optString("word"), args.optBoolean("correct", false))
                    ok
                }
                "save_mistake" -> {
                    db.saveMistake(args.optString("wrong"), args.optString("right"), args.optString("category"))
                    ok
                }
                "set_profile" -> {
                    val k = args.optString("key").trim().lowercase()
                    if (k in setOf("level", "interests", "goals", "notes")) {
                        db.setProfile(k, args.optString("value"))
                        ok
                    } else {
                        JSONObject().put("error", "unknown key")
                    }
                }
                else -> JSONObject().put("error", "unknown tool")
            }
        }
    }

    // ---------- תמלול ----------

    private fun addText(role: String, t: String) {
        val last = lines.lastOrNull()
        if (last != null && last.role == role && !breakNext) {
            last.text.append(t)
        } else {
            lines.add(Line(role, StringBuilder(t)))
            breakNext = false
        }
        renderTranscript()
    }

    private fun transcriptTail(): String {
        val sb = StringBuilder()
        for (l in lines.takeLast(6)) {
            sb.append(l.role).append(": ").append(l.text.toString().trim()).append('\n')
        }
        return sb.toString().take(600)
    }

    private fun showTranscript() = prefs.getBoolean("transcript", false)

    private fun applyTranscriptVisibility() {
        val show = showTranscript()
        scroll.visibility = if (show) View.VISIBLE else View.GONE
        wordView.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            if (show) ViewGroup.LayoutParams.WRAP_CONTENT else 0,
            if (show) 0f else 1f
        )
    }

    private fun showWord(word: String, hebrew: String) {
        if (kidMode()) return
        val showHe = prefs.getBoolean("showHebrew", true)
        wordView.text = if (showHe && hebrew.isNotBlank()) "$word\n$hebrew" else word
        wordView.visibility = View.VISIBLE
    }

    private fun startKeepAlive() {
        try {
            val i = Intent(this, TeacherService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        } catch (_: Exception) {
        }
    }

    private fun stopKeepAlive() {
        try { stopService(Intent(this, TeacherService::class.java)) } catch (_: Exception) {}
    }

    private fun renderTranscript() {
        if (!showTranscript()) return
        val sb = StringBuilder()
        for (l in lines) {
            sb.append(l.role).append(": ").append(l.text.toString().trim()).append("\n\n")
        }
        transcriptView.text = sb.toString()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------- הגדרות ----------

    private fun showSettings() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        fun lbl(t: String): TextView = TextView(this).apply {
            text = t
            setTextColor(Color.BLACK)
            setPadding(0, dp(12), 0, dp(2))
        }

        fun editField(value: String, hintText: String, multi: Boolean): EditText = EditText(this).apply {
            setText(value)
            hint = hintText
            textDirection = View.TEXT_DIRECTION_LTR
            if (multi) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 5
                gravity = Gravity.TOP
            } else {
                setSingleLine(true)
            }
        }

        val keyEdit = editField(prefs.getString("key", "") ?: "", "API key", false)
        val voiceEdit = editField(prefs.getString("voice", DEFAULT_VOICE) ?: DEFAULT_VOICE, "Voice name", false)
        val modelEdit = editField(prefs.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL, "Model", false)
        val promptEdit = editField(prefs.getString("prompt", null) ?: DEFAULT_PROMPT, "Prompt", true)

        val group = RadioGroup(this)
        val labels = arrayOf("רגיל", "סבלני (מומלץ ללימוד)", "סבלני מאוד")
        val radios = ArrayList<RadioButton>()
        for (t in labels) {
            val rb = RadioButton(this)
            rb.text = t
            rb.id = View.generateViewId()
            group.addView(rb)
            radios.add(rb)
        }
        radios[prefs.getInt("patience", 1).coerceIn(0, 2)].isChecked = true

        box.addView(lbl("מפתח API של Gemini (נשמר רק בטלפון)"))
        box.addView(keyEdit)
        box.addView(lbl("כמה זמן להמתין בשתיקה לפני שהמורה עונה"))
        box.addView(group)
        box.addView(lbl("שם הקול (ריק = ברירת מחדל)"))
        box.addView(voiceEdit)
        box.addView(lbl("שם המודל"))
        box.addView(modelEdit)
        val transcriptCb = CheckBox(this).apply {
            text = "הצג תמלול שיחה על המסך"
            isChecked = prefs.getBoolean("transcript", false)
        }
        val hebrewCb = CheckBox(this).apply {
            text = "הצג תרגום לעברית למילים חדשות"
            isChecked = prefs.getBoolean("showHebrew", true)
        }
        box.addView(transcriptCb)
        box.addView(hebrewCb)
        val kidCb = CheckBox(this).apply {
            text = "מצב שיחה בלבד (כפתור אחד, בלי תפריטים)"
            isChecked = prefs.getBoolean("kid", false)
        }
        val pinEdit = editField(prefs.getString("pin", DEFAULT_PIN) ?: DEFAULT_PIN, "קוד", false).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        box.addView(kidCb)
        box.addView(lbl("קוד (ספרות) לפתיחת ההגדרות במצב שיחה בלבד: לחיצה ארוכה על הכפתור"))
        box.addView(pinEdit)
        fun spinner(options: List<String>, selected: Int): Spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, options)
            setSelection(selected.coerceIn(0, options.size - 1))
        }
        val nameEdit = editField(teacherName(), "Teacher name", false)
        val slangSp = spinner(
            listOf("קל: דיבור יומיומי רגיל", "בינוני: סלנג נפוץ (מומלץ)", "גבוה: הרבה סלנג ניו יורקי"),
            prefs.getInt("slang", 1)
        )
        val moodSp = spinner(
            listOf("אקראי, שונה בכל שיחה (מומלץ)") + Memory.MOODS_HE,
            prefs.getInt("mood", -1) + 1
        )
        val paceSp = spinner(listOf("איטי וברור", "רגיל", "מהיר וזורם"), prefs.getInt("pace", 1))
        val corrSp = spinner(listOf("מעט תיקונים", "רגיל", "הרבה תיקונים"), prefs.getInt("corr", 1))
        val notesEdit = editField(prefs.getString("styleNotes", "") ?: "", "Extra style notes (English)", true)

        box.addView(lbl("סגנון המורה"))
        box.addView(lbl("שם המורה"))
        box.addView(nameEdit)
        box.addView(lbl("רמת סלנג"))
        box.addView(slangSp)
        box.addView(lbl("מצב רוח"))
        box.addView(moodSp)
        box.addView(lbl("קצב דיבור"))
        box.addView(paceSp)
        box.addView(lbl("תיקון טעויות"))
        box.addView(corrSp)
        box.addView(lbl("הוראות סגנון נוספות (באנגלית, לא חובה)"))
        box.addView(notesEdit)
        box.addView(lbl("הנחיות למורה (מתקדם, באנגלית)"))
        box.addView(promptEdit)

        val sv = ScrollView(this)
        sv.addView(box)

        AlertDialog.Builder(this)
            .setTitle("הגדרות")
            .setView(sv)
            .setPositiveButton("שמור") { _, _ ->
                val edit = prefs.edit()
                edit.putString("key", keyEdit.text.toString().trim())
                edit.putString("voice", voiceEdit.text.toString().trim())
                edit.putString("model", modelEdit.text.toString().trim())
                val promptText = promptEdit.text.toString().trim()
                if (promptText.isEmpty() || promptText == DEFAULT_PROMPT) edit.remove("prompt")
                else edit.putString("prompt", promptText)
                edit.putInt("patience", radios.indexOfFirst { it.isChecked }.coerceAtLeast(0))
                edit.putBoolean("transcript", transcriptCb.isChecked)
                edit.putBoolean("showHebrew", hebrewCb.isChecked)
                edit.putBoolean("kid", kidCb.isChecked)
                edit.putString("tname", nameEdit.text.toString().trim().ifEmpty { "Emma" })
                edit.putInt("slang", slangSp.selectedItemPosition)
                edit.putInt("mood", moodSp.selectedItemPosition - 1)
                edit.putInt("pace", paceSp.selectedItemPosition)
                edit.putInt("corr", corrSp.selectedItemPosition)
                edit.putString("styleNotes", notesEdit.text.toString().trim())
                edit.putString("pin", pinEdit.text.toString().trim().ifEmpty { DEFAULT_PIN })
                edit.apply()
                applyKidMode()
                renderTranscript()
                val msg = if (active) "נשמר. השינויים יחולו בשיחה הבאה" else "נשמר"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("ביטול", null)
            .show()
    }

    // ---------- התקדמות ----------

    private fun showProgress() {
        val st = db.stats()
        val tot = db.usageTotals()
        val weekAgo = System.currentTimeMillis() - 7L * 24L * 60L * 60L * 1000L
        fun ltr(s: String) = "\u202A" + s + "\u202C"

        val sb = StringBuilder()
        sb.append("רמה (הערכת המורה): ").append(db.getProfile("level") ?: "עדיין לא נקבעה").append("\n")
        sb.append("שיחות: ${st.lessons}   זמן שיחה: ${st.minutes} דקות\n\n")
        sb.append("מילים חדשות שנלמדו: ${st.words} (בשבוע האחרון: ${db.newWordsSince(weekAgo)})\n")
        sb.append("מילים בשליטה: ${st.mastered}   ממתינות לחזרה: ${st.due}\n")
        sb.append("המורה השתמשה במילים האלה: ${tot.teacher} פעמים\n")
        sb.append("התלמידה חזרה עליהן ואמרה אותן: ${tot.said} פעמים\n")
        val tries = tot.good + tot.bad
        sb.append("שימוש עצמאי נכון במשפט משלה: ${tot.good} מתוך $tries\n")

        val words = db.wordProgress(40)
        if (words.isNotEmpty()) {
            sb.append("\nכל מילה:\n")
            for (w in words) {
                sb.append("• ").append(ltr(w.word))
                if (w.hebrew.isNotBlank()) sb.append(" – ").append(w.hebrew)
                sb.append("\n   מורה: ${w.teacher} · התלמידה: ${w.said}")
                val t = w.good + w.bad
                if (t > 0) sb.append(" · שימוש נכון: ${w.good} מתוך $t")
                sb.append("\n")
            }
        }
        val mistakes = db.topMistakes(5)
        if (mistakes.isNotEmpty()) {
            sb.append("\nטעויות חוזרות:\n")
            for (m in mistakes) sb.append("• ").append(ltr("${m.wrong} → ${m.right}")).append(" (${m.count})\n")
        }
        val tv = TextView(this).apply {
            text = sb.toString()
            textSize = 16f
            setTextColor(Color.BLACK)
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        val sv = ScrollView(this)
        sv.addView(tv)
        AlertDialog.Builder(this).setTitle("התקדמות").setView(sv).setPositiveButton("סגור", null).show()
    }
}
