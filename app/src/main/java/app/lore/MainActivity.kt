package app.lore

import android.app.*
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.Color
import android.graphics.Typeface
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.text.style.ForegroundColorSpan
import org.json.JSONArray
import android.media.MediaPlayer
import android.net.Uri
import android.os.*
import android.provider.DocumentsContract as DC
import android.text.*
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.util.TypedValue
import android.widget.*
import org.json.JSONObject

class Doc(val id: String, val name: String, val dir: Boolean)
class Line(val start: Int, val end: Int, val text: String)
class Chapter(val title: String, val list: Boolean, val paras: List<String>)     // list: a glossary, one entry per line
class Book(val title: String, val chapters: List<Chapter>) { var at = 0 }        // at: the chapter on screen

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("lore", MODE_PRIVATE) }
    private val db by lazy {
        val f = getDatabasePath("vocabulary-2.db")
        if (!f.exists()) {
            f.parentFile!!.mkdirs()
            val tmp = java.io.File(f.path + ".part")
            assets.open("vocabulary.db").use { i -> tmp.outputStream().use { i.copyTo(it) } }
            tmp.renameTo(f)
        }
        SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READONLY)
    }
    private var tree: Uri? = null                               // folder of what is being listed or played
    private val mainTree get() = prefs.getString("tree", null)?.let { Uri.parse(it) }
    private var openList: Triple<String, String, String>? = null   // playlist page that is open: folder uri, folder id, name
    private var saved = JSONObject()                            // saved words, cached for highlighting
    private val yellow = Color.parseColor("#FFD51F")            // same as the PC app: saved words
    private val blue = Color.parseColor("#6EC1FF")              // new words
    // yellow fades as a word is learned: level 1 strongest, level 4 faintest, 5 and ignored have none
    private fun fade(n: Int) = (yellow and 0xFFFFFF) or (listOf(0x99, 0x77, 0x55, 0x33)[n - 1] shl 24)
    private fun solid(n: Int, base: Int = surface): Int {
        if (n >= 5) return Color.rgb(60, 66, 70)
        val a = listOf(0x99, 0x77, 0x55, 0x33)[n - 1] / 255f
        fun mix(from: Int, to: Int) = (from + (to - from) * a).toInt()
        return Color.rgb(mix(Color.red(base), Color.red(yellow)), mix(Color.green(base), Color.green(yellow)), mix(Color.blue(base), Color.blue(yellow)))
    }
    private fun levelText(o: JSONObject) = if (o.optInt("level", 1) == 0) "Ignored" else "Level ${o.optInt("level", 1)}"
    private val ptDb by lazy {
        val f = getDatabasePath("en-pt.sqlite3")
        if (!f.exists()) {
            f.parentFile!!.mkdirs()
            val tmp = java.io.File(f.path + ".part")
            assets.open("en-pt.sqlite3").use { i -> tmp.outputStream().use { i.copyTo(it) } }
            tmp.renameTo(f)
        }
        SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READONLY)
    }

    private fun portuguese(w: String): String {
        val found = linkedSetOf<String>()
        ptDb.rawQuery("SELECT trans_list FROM simple_translation WHERE written_rep = ? COLLATE NOCASE ORDER BY max_score DESC",
            arrayOf(w)).use { while (it.moveToNext()) it.getString(0)?.split("|")?.forEach { t -> found.add(t.trim()) } }
        return found.take(6).joinToString(", ")
    }
    private val fonts = listOf("Sans" to Typeface.SANS_SERIF, "Serif" to Typeface.SERIF, "Mono" to Typeface.MONOSPACE)
    private var player: MediaPlayer?                            // the player lives in Playback, so it outlives this screen
        get() = Playback.player
        set(v) { Playback.player = v }
    private var key = ""                                        // lesson path inside the chosen folder
    private var lines = listOf<Line>()
    private var current = -1
    private var book: Book? = null                              // the open lesson is a book with chapters
    private val inLesson get() = player != null || book != null
    private var speed: Float
        get() = Playback.speed
        set(v) { Playback.speed = v }
    private var repeat = false
    private var queueLabel: TextView? = null                    // "Audio 3 of 24 · play 2 of 3" under the title while Play all runs
    private var baseSubtitle = ""
    private var shown = false                                   // in front and screen on: otherwise nothing is redrawn
    private var lastSave = 0L
    private var list: ListView? = null
    private var playIcon: ImageView? = null
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { follow(); handler.postDelayed(this, 250) }
    }

    override fun onCreate(state: Bundle?) {
        setTheme(R.style.Lore)
        super.onCreate(state)
        if (!Playback.crashHooked) {                            // remember a crash, so the next launch can show what it was
            Playback.crashHooked = true
            val store = applicationContext.getSharedPreferences("lore", MODE_PRIVATE)
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                try { store.edit().putString("crash", android.util.Log.getStackTraceString(error)).commit() } catch (x: Throwable) {}
                previous?.uncaughtException(thread, error)
            }
        }
        tab = state?.getInt("tab") ?: 0
        val crash = prefs.getString("crash", null)               // the last run crashed: show what happened before anything else
        if (crash != null) { showCrash(crash); return }
        if (state == null && Playback.player == null) {         // cold start: the logo is drawn first, the real screen is built right after it
            pendingStart = true
            splashCover()
            afterFirstFrame { startApp(true) }
        } else startApp(false)
    }

    private var pendingStart = false                            // true until the real screen has been built behind the logo
    private fun startApp(deferred: Boolean) {
        pendingStart = false
        window.setBackgroundDrawableResource(R.color.window)    // the logo window background is only for the first moments
        saved = merged()
        if (Playback.player != null && pickUp()) return
        launchHome()
        if (deferred) syncTerms()                               // onResume skipped it while the logo was drawn
    }

    // runs once the first frame (the logo) is on screen; a short timer covers the case that no frame is drawn
    private fun afterFirstFrame(go: () -> Unit) {
        var done = false
        var listener: ViewTreeObserver.OnDrawListener? = null
        val run = Runnable {
            if (done) return@Runnable
            done = true
            listener?.let { l -> window.decorView.viewTreeObserver.let { if (it.isAlive) it.removeOnDrawListener(l) } }
            go()
        }
        listener = ViewTreeObserver.OnDrawListener { handler.post(run) }
        window.decorView.viewTreeObserver.addOnDrawListener(listener)
        handler.postDelayed(run, 400)
    }

    private fun launchHome() {
        try { prefs.getString("tree", null)?.let { open(Uri.parse(it)) } ?: browse() }
        catch (e: Throwable) { showCrash(android.util.Log.getStackTraceString(e)) }
    }

    // opening screen: the logo on its dark background. It only lies over the real screen for 2.5 s.
    private fun splashCover() {
        try {
            val decor = window.decorView as ViewGroup
            val bars = window.statusBarColor to window.navigationBarColor
            val cover = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#171715")); isClickable = true }
            cover.addView(ImageView(this).apply { setImageResource(R.drawable.ic_logo); scaleType = ImageView.ScaleType.FIT_CENTER },
                FrameLayout.LayoutParams(dp(270), dp(61), Gravity.CENTER))
            window.statusBarColor = Color.parseColor("#171715")
            window.navigationBarColor = Color.parseColor("#171715")
            decor.addView(cover, ViewGroup.LayoutParams(-1, -1))
            handler.postDelayed({
                try { decor.removeView(cover); window.statusBarColor = bars.first; window.navigationBarColor = bars.second } catch (e: Exception) {}
            }, 2500)
        } catch (e: Exception) {}
    }

    // what went wrong the last time, with a way to copy it and a way to carry on
    private fun showCrash(text: String) {
        val box = column().apply { setBackgroundColor(Color.BLACK); setPadding(dp(18), dp(40), dp(18), dp(18)) }
        box.addView(label("COMPANION closed unexpectedly", 20f, ink).apply { typeface = Typeface.DEFAULT_BOLD })
        box.addView(label("Copy this text and send it, so it can be fixed.", 13f, muted).apply { setPadding(0, dp(6), 0, dp(12)) })
        val details = label(text.take(6000), 11f, muted).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }
        box.addView(ScrollView(this).apply { addView(details) }, LinearLayout.LayoutParams(-1, 0, 1f))
        fun button(name: String, go: () -> Unit) = label(name, 14f, ink).apply {
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; background = round(soft, 12)
            setPadding(0, dp(13), 0, dp(13)); setOnClickListener { go() }
        }
        box.addView(LinearLayout(this).apply {
            addView(button("Copy") {
                (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("COMPANION crash", text))
                toast("Copied")
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
            addView(button("Continue") { prefs.edit().remove("crash").apply(); recreate() }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(6) })
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        setContentView(box)
    }

    override fun onSaveInstanceState(out: Bundle) { out.putInt("tab", tab); super.onSaveInstanceState(out) }
    override fun onStart() {
        super.onStart()
        shown = true
        if (player != null) { current = -1; follow() }          // redraw what was skipped while the screen was off
    }
    override fun onStop() { shown = false; super.onStop() }
    override fun onPause() { clearSelection(); savePosition(); super.onPause() }
    override fun onDestroy() {
        // finished by the user: stop. Destroyed by the system while the audio plays: let it play on
        if (!isFinishing && Playback.playing) detach() else close()
        handler.removeCallbacks(folderRefresh)
        try { contentResolver.unregisterContentObserver(folderObserver) } catch (e: Exception) { }
        super.onDestroy()
    }

    private fun detach() {
        tip?.dismiss(); tip = null
        savePosition(); readerDetach(); handler.removeCallbacks(tick)
        Playback.stepLine = null
        player?.setOnCompletionListener { Playback.release() }
        playIcon = null; seekBar = null; queueLabel = null
    }

    // Android closed this screen while the lesson kept playing: show it again without restarting the audio
    private fun pickUp(): Boolean {
        val e = prefs.obj("last").optJSONObject("item") ?: return false
        if (mainTree == null) return false
        openSaved(e, e.getJSONArray("folder").optJSONArray(0)?.optString(1) == "Playlists", true)
        return player != null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (opening) { opening = false; openToken++; hideOpening(); browse() }      // cancel a lesson that is still opening
        else if (reader != null && rSettings?.visibility == View.VISIBLE) rHideAll()
        else if (reviewing) leaveReview()
        else if (selLine >= 0) closeTip()
        else if (inLesson) { close(); browse() }
        else if (tab == 1 && openList != null) { openList = null; browse() }
        else if (tab == 0 && homeView != 0) { homeView = 0; browse() }
        else if (tab != 0) { tab = 0; browse() }
        else super.onBackPressed()
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row(vararg v: View) = LinearLayout(this).apply { v.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f)) } }
    private fun button(label: String, action: (Button) -> Unit) = Button(this).apply { text = label; setOnClickListener { action(this) } }
    private fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }   // safe from background threads too

    private fun open(uri: Uri) {
        tree = uri
        browse()
    }

    // Folder listings come from the storage provider and can take 100+ ms each. They are kept for 5 minutes, so
    // opening a lesson right after its folder was shown does not list the folders again.
    // The cache is emptied when a watched folder changes and whenever the app comes back to the front.
    private val kidsCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<Doc>>>()
    // Every folder that gets listed is also watched: new, renamed or deleted files empty the cache and refresh the screen.
    private val watched = HashSet<String>()
    private val folderObserver = object : android.database.ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            kidsCache.clear(); infos.clear(); openedBooks.clear()
            handler.removeCallbacks(folderRefresh)
            handler.postDelayed(folderRefresh, 700)             // several changes at once (a copy of many files) give one refresh
        }
    }
    private val folderRefresh = Runnable { if (listsFolders() && !inLesson && !reviewing && !opening && !pendingStart) browse() }
    private fun listsFolders() = (tab == 0 && homeView == 3) || tab == 1   // the screens that show folder contents
    private fun watch(root: Uri, id: String, key: String) {
        val added = synchronized(watched) { watched.add(key) }
        if (added) try {
            contentResolver.registerContentObserver(DC.buildChildDocumentsUriUsingTree(root, id), false, folderObserver)
        } catch (e: Exception) { }
    }
    private val digits = Regex("\\d+")
    private fun children(id: String, root: Uri = tree!!): List<Doc> {
        val ck = "$root|$id"
        kidsCache[ck]?.let { if (System.currentTimeMillis() - it.first < 300_000) return it.second }
        val out = mutableListOf<Doc>()
        var ok = true
        val cols = arrayOf(DC.Document.COLUMN_DOCUMENT_ID, DC.Document.COLUMN_DISPLAY_NAME, DC.Document.COLUMN_MIME_TYPE)
        try {
            contentResolver.query(DC.buildChildDocumentsUriUsingTree(root, id), cols, null, null, null)?.use {
                while (it.moveToNext()) out.add(Doc(it.getString(0), it.getString(1), it.getString(2) == DC.Document.MIME_TYPE_DIR))
            }
        } catch (e: Exception) { ok = false; toast("Can't read the folder. Choose it again.") }
        // natural order: 2 before 10
        val sorted = out.sortedBy { d -> digits.replace(d.name.lowercase()) { it.value.padStart(8, '0') } }
        if (ok) { kidsCache[ck] = System.currentTimeMillis() to sorted; watch(root, id, ck) }
        return sorted
    }

    private val themes = arrayOf("Midnight", "Signature", "Focus", "Lithium")
    private val chosenTheme get() = prefs.getInt("theme", 1)     // the one picked in Settings
    private var plainText = false                               // this lesson's text is JSON/TXT: no timing, so Lithium only
    private val theme get() = if (plainText) 3 else chosenTheme   // JSON/TXT lessons have no timing: they always open in Lithium, which needs none
    private val karaoke get() = theme == 1
    private val green = Color.parseColor("#34D399")
    private val page = Color.parseColor("#111416")
    private val surface = Color.parseColor("#171B1D")
    private val soft = Color.parseColor("#17312A")
    private val ink = Color.parseColor("#EEF1F2")
    private val muted = Color.parseColor("#9AA4AB")
    private val edge = Color.parseColor("#2A3033")
    private var seekBar: SeekBar? = null
    private fun fontIndex() = prefs.getInt("font", 0)
    // Signature and Focus share one spacing; Midnight (also used by JSON/TXT lessons) has its own, default 1.15
    private fun otherSpacing() = prefs.getFloat("spacing", 1.3f)
    private fun midnightSpacing() = prefs.getFloat("spacingMidnight", 1.15f)
    private fun lineSpacing() = if (theme == 0) midnightSpacing() else otherSpacing()
    private fun focused() = theme == 2 && lines.any { it.start >= 0 }

    private fun paint(root: View) {
        root.setBackgroundColor(page)
        window.statusBarColor = page
        window.navigationBarColor = page
        lightBars(false)
    }

    // ---- daily goal: minutes of listening per day
    private fun goalMinutes() = prefs.getInt("goal", 30).coerceAtLeast(1)

    private fun todayMs(): Long { flushStats(); return today().optLong("ms") }

    // A day counts toward the streak if its goal was reached when it happened ("met"),
    // or if its listening time covers the current goal (older days, lowered goals).
    private fun dayMet(day: JSONObject?) = day != null &&
        (day.optBoolean("met") || day.optLong("ms") >= goalMinutes() * 60000L)

    // returns (current streak, best streak). Today not being finished yet doesn't break the streak.
    private fun goalStreaks(all: JSONObject): Pair<Int, Int> {
        val cal = java.util.Calendar.getInstance()
        val todayKey = dayFormat.format(cal.time)
        var current = 0
        if (!dayMet(all.optJSONObject(todayKey))) cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
        while (dayMet(all.optJSONObject(dayFormat.format(cal.time)))) { current++; cal.add(java.util.Calendar.DAY_OF_YEAR, -1) }
        var best = 0
        var run = 0
        var prev: java.util.Calendar? = null
        for (k in all.keys().asSequence().filter { dayMet(all.optJSONObject(it)) }.sorted()) {
            val d = java.util.Calendar.getInstance().apply { time = dayFormat.parse(k)!! }
            val next = prev?.clone() as java.util.Calendar?
            next?.add(java.util.Calendar.DAY_OF_YEAR, 1)
            run = if (next != null && dayFormat.format(next.time) == k) run + 1 else 1
            best = maxOf(best, run)
            prev = d
        }
        return current to maxOf(best, current)
    }

    private fun goalDialog() {
        val presets = listOf(30, 60, 120)
        val now = goalMinutes()
        val names = presets.map { "$it minutes" } + (if (now in presets) "Custom…" else "Custom… ($now min)")
        AlertDialog.Builder(this).setTitle("Daily goal")
            .setSingleChoiceItems(names.toTypedArray(), presets.indexOf(now).let { if (it < 0) 3 else it }) { d, i ->
                d.dismiss()
                if (i < presets.size) setGoal(presets[i]) else customGoal()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun customGoal() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(goalMinutes().toString()); setSelection(text.length)
            hint = "Minutes per day"
        }
        val box = column().apply { setPadding(dp(24), dp(8), dp(24), 0); addView(input) }
        AlertDialog.Builder(this).setTitle("Custom goal (minutes)").setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val n = input.text.toString().trim().toIntOrNull()
                if (n == null || n < 1) toast("Enter a number of minutes, 1 or more.") else setGoal(minOf(n, 1440))
            }.show()
    }

    private fun setGoal(minutes: Int) {
        prefs.edit().putInt("goal", minutes).apply()
        toast("Daily goal: $minutes minutes")
        browse()
    }

    private val appVersion = "1.0.0"                            // keep in step with versionName in AndroidManifest.xml

    private fun aboutDialog() {
        val box = column().apply { setPadding(dp(24), dp(4), dp(24), dp(12)) }
        box.addView(label("Version $appVersion", 13f, muted))
        box.addView(label("COMPANION helps you learn a language by listening to lessons and reading along, with your own audio and text files.", 15f, ink).apply { setPadding(0, dp(8), 0, 0) })
        fun part(title: String, text: String) {
            box.addView(label(title, 15f, green).apply { typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(16), 0, dp(4)) })
            box.addView(label(text, 14f, ink))
        }
        part("Lessons", "Choose your lessons folder. A lesson is an MP3 with its text (SRT, VTT, TXT or JSON). A JSON book with chapters works with or without audio. Library lists every lesson in one place. Home shows today's listening and what you have in progress, and My History keeps the finished ones.")
        part("Listening and reading", "Play, pause, skip 10 seconds and change the speed. With timed text (SRT or VTT) the text follows the audio and you can repeat a line. Audio keeps playing with the screen off.")
        part("Words", "Tap a word to see its meaning and save it with a level from 1 (new) to 5 (known), or ignore it. Saved words are highlighted in your lessons.")
        part("Vocabulary and flashcards", "Filter your words by one or more levels and review them in rounds of up to 10 cards. Good moves a word up one level (levels 1 to 4); Again brings it back.")
        part("Playlists", "Add playlist folders, then play them in order or at random, repeating each audio as often as you like.")
        part("Goals and stats", "Set a daily listening goal and follow your time, finished lessons and streak.")
        part("Appearance and backup", "Pick a theme and text settings. Export your words and positions, or your stats, and import them again.")
        AlertDialog.Builder(this).setTitle("About Companion")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Close", null).show()
    }

    private fun themeDialog() {
        val order = listOf(1, 0, 2, 3)                           // Signature first
        AlertDialog.Builder(this).setTitle("Theme").setSingleChoiceItems(order.map { themes[it] + if (it == 1) " (default)" else "" }.toTypedArray(), order.indexOf(chosenTheme)) { d, i ->
            prefs.edit().putInt("theme", order[i]).apply()
            d.dismiss()
            recreate()
        }.show()
    }

    private var tab = 0
    private var homeView = 0                                    // 0 Home, 1 all of Continue Studying, 2 My History page, 3 Library page

    private fun folderOf(e: JSONObject) = e.getJSONArray("folder").let { f ->
        (0 until f.length()).map { f.getJSONArray(it).getString(0) to f.getJSONArray(it).getString(1) }
    }

    // Lessons you have opened, newest first. finished = false: started and not finished (Continue Studying).
    // finished = true: completed lessons (My History).
    private fun studyList(finished: Boolean): List<Pair<String, JSONObject>> {
        val h = prefs.obj("history")
        if (!prefs.getBoolean("historySeeded", false)) {         // keep the lesson that was played before history existed
            prefs.obj("last").optJSONObject("item")?.let { e -> h.put(path(folderOf(e), e.getString("name")), e) }
            prefs.edit().putString("history", h.toString()).putBoolean("historySeeded", true).apply()
        }
        val p = posAll()
        return h.keys().asSequence().mapNotNull { k ->
            val e = h.optJSONObject(k) ?: return@mapNotNull null
            val s = p.optJSONObject(k) ?: return@mapNotNull null
            if (s.optBoolean("done") != finished || (!finished && s.optInt("ms") <= 0)) null else Triple(k, e, s.optLong("at"))
        }.sortedByDescending { it.third }.map { it.first to it.second }.toList()
    }

    private fun remember(audio: Doc, folder: List<Pair<String, String>>) {
        val h = prefs.obj("history")
        h.put(key, entry(audio, folder))
        if (h.length() > 300) h.keys().asSequence().toList().sortedBy { h.getJSONObject(it).optLong("at") }
            .take(h.length() - 300).forEach { h.remove(it) }
        prefs.edit().putString("history", h.toString()).apply()
    }

    private fun forget(k: String, name: String) {
        AlertDialog.Builder(this).setTitle("Remove “${stemOf(name)}”?")
            .setMessage("It leaves Continue Studying and My History. Your progress stays saved.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove") { _, _ ->
                prefs.edit().putString("history", prefs.obj("history").apply { remove(k) }.toString()).apply()
                browse()
            }.show()
    }

    private fun studyCard(into: LinearLayout, k: String, e: JSONObject) {
        val queued = e.getJSONArray("folder").optJSONArray(0)?.optString(1) == "Playlists"
        lessonCard(into, k, e.getString("name"), e.optBoolean("plain"), { forget(k, e.getString("name")) }, e.optString("title")) { openSaved(e, queued) }
    }

    private fun divider(into: LinearLayout) = into.addView(View(this).apply { setBackgroundColor(edge) },
        LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(10); bottomMargin = dp(18) })

    private fun section(into: LinearLayout, title: String, finished: Boolean, limit: Int, view: Int, empty: String) {
        val list = studyList(finished)
        into.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label(title, 18f, ink).apply { typeface = Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(0, -2, 1f))
            if (list.isNotEmpty()) addView(label(if (list.size > limit) "See all (${list.size})" else "See all", 13f, green).apply {
                typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                background = round(soft, 22); setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener { homeView = view; browse() }
            }, LinearLayout.LayoutParams(-2, dp(36)))
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        if (list.isEmpty()) into.addView(label(empty, 13f, muted).apply { setPadding(0, 0, 0, dp(6)) })
        for ((k, e) in list.take(limit)) studyCard(into, k, e)
    }
    // the progress store and the saved words are read once per screen, not once per lesson card
    private var posCache: JSONObject? = null
    private var wordCounts: Map<String, Int>? = null
    private var libToken = 0
    private fun posAll() = posCache ?: prefs.obj("pos").also { posCache = it }
    private fun counts() = wordCounts ?: HashMap<String, Int>().also { m ->
        for (w in saved.keys()) { val l = saved.getJSONObject(w).optString("lesson"); m[l] = (m[l] ?: 0) + 1 }
        wordCounts = m
    }
    private fun ripple(base: android.graphics.drawable.Drawable, radius: Int): android.graphics.drawable.Drawable =
        android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x3334D399), base, round(Color.WHITE, radius))
    private var levels = setOf<Int>()                           // vocabulary levels picked, empty = all
    private var fromPlaylist = false

    private fun stemOf(name: String) = name.substringBeforeLast('.')
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun round(color: Int, radius: Int = 14) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun label(t: String, size: Float, color: Int) = TextView(this).apply { text = t; textSize = size; setTextColor(color) }
    private fun icon(res: Int, color: Int) = ImageView(this).apply {
        setImageResource(res); setColorFilter(color); scaleType = ImageView.ScaleType.FIT_CENTER
    }

    // rounded progress bar: grey track, green fill, same as the demo
    private fun bar(pct: Int) = LinearLayout(this).apply {
        weightSum = 100f
        background = round(Color.parseColor("#2F363A"), 6)
        clipToOutline = true
        addView(View(context).apply { background = round(green, 6) }, LinearLayout.LayoutParams(0, -1, pct.coerceIn(0, 100).toFloat()))
    }

    // big = taller card with a larger icon and text, chevron = arrow on the right for cards that open a page
    private fun card(into: LinearLayout, image: Int, title: String, sub: String, action: String,
                     pct: Int? = null, hold: (() -> Unit)? = null, big: Boolean = false, chevron: Boolean = false, tap: () -> Unit) {
        val pad = if (big) 18 else 12
        val c = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = ripple(round(surface).apply { setStroke(dp(1), edge) }, 14)
            setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
            setOnClickListener { tap() }
            hold?.let { h -> setOnLongClickListener { h(); true } }
        }
        val box = if (big) 56 else 42
        val inset = if (big) 14 else 10
        c.addView(icon(image, green).apply { background = round(soft, if (big) 16 else 12); setPadding(dp(inset), dp(inset), dp(inset), dp(inset)) },
            LinearLayout.LayoutParams(dp(box), dp(box)))
        val text = column().apply { setPadding(dp(if (big) 16 else 12), 0, dp(12), 0) }
        text.addView(label(title, if (big) 18f else 15f, ink).apply { typeface = Typeface.DEFAULT_BOLD })
        if (sub.isNotEmpty()) text.addView(label(sub, if (big) 13f else 12f, muted))
        if (pct != null) text.addView(bar(pct), LinearLayout.LayoutParams(-1, dp(12)).apply { topMargin = dp(6) })
        c.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        if (action.isNotEmpty()) c.addView(label(action, 13f, green).apply {
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            background = round(soft, 22); setPadding(dp(12), 0, dp(12), 0)
        }, LinearLayout.LayoutParams(-2, dp(44)))
        if (chevron) c.addView(icon(R.drawable.ic_chev, muted).apply { rotation = 180f }, LinearLayout.LayoutParams(dp(22), dp(22)))
        into.addView(c, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
    }

    private fun lessonCard(into: LinearLayout, k: String, name: String, plain: Boolean, hold: () -> Unit, title: String = "", tap: () -> Unit) {
        val pos = posAll().optJSONObject(k)
        val ms = pos?.optInt("ms") ?: 0
        val length = pos?.optInt("dur") ?: 0
        val pct = if (pos?.optBoolean("done") == true) 100 else if (length > 0) (ms * 100L / length).toInt() else 0
        val count = counts()[k] ?: 0
        val course = k.substringBeforeLast('/', "Lesson").substringAfterLast('/')
        card(into, if (plain) R.drawable.ic_book else R.drawable.ic_mic, title.ifEmpty { stemOf(name) }, "$course · $count words",
            "", pct, hold, tap = tap)                           // no button: tapping the card opens the lesson
    }

    private class Term(val parts: List<String>, val separable: Boolean, val translation: String, val lemma: String)
    private var fileWords = JSONObject()
    private var exportedAt = 0L
    private var terms = mapOf<String, List<Term>>()
    private var stamp = ""

    private fun norm(t: String) = t.trim().lowercase().replace('’', '\'')

    // words from the Terms file, overridden by levels chosen in the app after that export
    private fun merged(): JSONObject {
        val out = JSONObject(fileWords.toString())
        val mine = prefs.obj("words")
        for (k in mine.keys()) if (!out.has(k) || mine.getJSONObject(k).optLong("at") > exportedAt) out.put(k, mine.getJSONObject(k))
        return out
    }

    // newest vocabulary*.json and newest .csv in <lessons>/Terms
    private fun loadTerms() {
        val roots = listOfNotNull(mainTree) + folders().map { Uri.parse(it) }
        if (roots.isEmpty()) return
        val playing = tree
        try {
            var json: Src? = null
            var csv: Src? = null
            val cols = arrayOf(DC.Document.COLUMN_DOCUMENT_ID, DC.Document.COLUMN_DISPLAY_NAME, DC.Document.COLUMN_LAST_MODIFIED)
            for (root in roots) {
                tree = root
                val dir = dirNamed(children(DC.getTreeDocumentId(root)), "terms") ?: continue
                contentResolver.query(DC.buildChildDocumentsUriUsingTree(root, dir.id), cols, null, null, null)?.use {
                    while (it.moveToNext()) {
                        val name = it.getString(1).lowercase()
                        val file = Src(root, it.getString(0), it.getLong(2))
                        if (name.endsWith(".json") && "vocabulary" in name && file.at >= (json?.at ?: 0L)) json = file
                        if (name.endsWith(".csv") && file.at >= (csv?.at ?: 0L)) csv = file
                    }
                }
            }
            val now = "${roots.size} ${json?.id}${json?.at} ${csv?.id}${csv?.at}"
            if (now == stamp) return
            fun read(f: Src) = contentResolver.openInputStream(DC.buildDocumentUriUsingTree(f.tree, f.id))!!
                .bufferedReader().use { it.readText() }.removePrefix("\uFEFF")
            val words = JSONObject()
            var at = 0L
            val found = mutableListOf<Term>()
            json?.let { f ->
                val o = JSONObject(read(f))
                at = o.optString("exportedAt").toLongOrNull() ?: f.at
                val list = o.getJSONArray("vocabulary")
                for (i in 0 until list.length()) {
                    val v = list.getJSONObject(i)
                    val w = norm(v.optString("text"))
                    if (w.isEmpty()) continue
                    val def = listOf(v.optString("translation"), v.optString("note")).filter { it.isNotBlank() && it != "null" }.joinToString("\n")
                    words.put(w, JSONObject().put("def", def).put("level", v.optInt("level", 1)).put("at", at))
                    if (' ' in w) found.add(Term(w.split(Regex("\\s+")), false, def, w))
                }
            }
            csv?.let { f ->
                val rows = read(f).lines().filter { it.isNotBlank() }.map { csvRow(it) }
                val head = rows.firstOrNull()?.map { norm(it) } ?: return@let
                fun col(r: List<String>, n: String) = r.getOrNull(head.indexOf(n)) ?: ""
                for (r in rows.drop(1)) {
                    val w = norm(col(r, "word"))
                    if (w.isNotEmpty()) found.add(Term(w.split(Regex("\\s+")), col(r, "separable") == "yes",
                        col(r, "translation"), norm(col(r, "lemma")).ifEmpty { w }))
                }
            }
            fileWords = words; exportedAt = at; stamp = now
            terms = found.filter { it.parts.size > 1 }.groupBy { it.parts[0] }
            saved = merged()
        } catch (e: Exception) { toast("Terms files: ${e.message}") }
        finally { tree = playing }
    }

    private fun csvRow(line: String): List<String> {
        val out = mutableListOf(StringBuilder())
        var quoted = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (c == '"' && quoted && line.getOrNull(i + 1) == '"') { out.last().append('"'); i++ }
            else if (c == '"') quoted = !quoted
            else if (c == ',' && !quoted) out.add(StringBuilder())
            else out.last().append(c)
            i++
        }
        return out.map { it.toString() }
    }

    override fun onResume() {
        super.onResume()
        if (pendingStart) return                                // the logo is still being shown: terms load after the home screen is built
        syncTerms()
    }

    private var resumedOnce = false
    private fun syncTerms() {
        val back = resumedOnce                                  // true when the app returns from the background
        resumedOnce = true
        if (back) { kidsCache.clear(); infos.clear(); openedBooks.clear() }      // files may have been added meanwhile: list the folders again
        val before = stamp
        loadTerms()
        if (before != stamp) { if (!inLesson) { if (!reviewing) browse() } else refresh() }
        else if (back && listsFolders() && !inLesson && !reviewing && !opening) browse()
    }

    // phrases: blue underline = new, yellow = learning, none = known
    private val wordRegex = Regex("\\p{L}+(['’]\\p{L}+)*")
    private var ownFor: JSONObject? = null
    private var own = mapOf<String, List<Term>>()

    // known phrases in a line: from the CSV, the vocabulary file and levels saved in the app
    private fun matches(text: String): List<Pair<Term, List<Int>>> {
        if (ownFor !== saved) {
            ownFor = saved
            own = saved.keys().asSequence().filter { ' ' in it }.map { Term(it.split(" "), false, "", it) }.toList().groupBy { it.parts[0] }
        }
        val t = wordRegex.findAll(text).toList()
        fun joined(a: Int) = text.substring(t[a].range.last + 1, t[a + 1].range.first).isBlank()
        val out = mutableListOf<Pair<Term, List<Int>>>()
        var i = 0
        while (i < t.size) {
            var hit: List<Int>? = null
            val first = norm(t[i].value)
            for (term in (own[first].orEmpty() + terms[first].orEmpty()).sortedByDescending { it.parts.size }) {
                val at = mutableListOf(i)
                for (p in 1 until term.parts.size) {
                    val last = at.last()
                    val reach = if (p == 1 && term.separable) 4 else 1
                    val next = (last + 1..minOf(last + reach, t.lastIndex))
                        .firstOrNull { norm(t[it].value) == term.parts[p] && (last until it).all { k -> joined(k) } } ?: break
                    at.add(next)
                }
                if (at.size == term.parts.size) { hit = at; out.add(term to at); break }
            }
            i = (hit?.last() ?: i) + 1
        }
        return out
    }

    // blue underline = new, yellow = learning, none = known
    private fun underline(s: SpannableStringBuilder, base: Int, text: String) {
        val t = wordRegex.findAll(text).toList()
        for ((term, at) in matches(text)) {
            val level = (saved.optJSONObject(term.parts.joinToString(" ")) ?: saved.optJSONObject(term.lemma))?.optInt("level", 1)
            val color = if (level == null) blue else if (level in 1..4) (yellow and 0xFFFFFF) or ((0xFF - (level - 1) * 0x33) shl 24) else continue
            var from = 0
            for (k in at.indices) if (k == at.lastIndex || at[k + 1] != at[k] + 1) {
                s.setSpan(Under(color), base + t[at[from]].range.first, base + t[at[k]].range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                from = k + 1
            }
        }
    }

    // ---- click-by-click selection
    private var selLine = -1
    private var selFrom = 0
    private var selTo = 0
    private var anchor = 0
    private var tip: PopupWindow? = null

    private var resumeAfterTip = false          // audio was playing when the lookup opened
    private var tipFull = false                 // the lookup opens compact; "More" opens it full
    private var tipRedo: (() -> Unit)? = null   // draws the current lookup again (compact <-> full)

    // the person closed the lookup (✕, Close, a level, a tap elsewhere): carry on with the audio
    private fun closeTip() {
        val go = resumeAfterTip
        clearSelection()
        if (go && player?.isPlaying == false) toggle()
    }

    private fun clearSelection() {
        resumeAfterTip = false; tipFull = false; tipRedo = null
        tip?.dismiss(); tip = null
        if (reader != null) rCloseLookup()
        if (selLine >= 0) { selLine = -1; refresh() }
    }

    private fun select(view: TextView?, line: Int, k: Int, spanEnd: Int) {
        if (player?.isPlaying == true) { toggle(); resumeAfterTip = true }
        val found = matches(lines[line].text)
        if (line != selLine) {
            selLine = line
            anchor = k; selFrom = k; selTo = k
        } else if (k in selFrom..selTo) {
            if (selFrom == selTo) { closeTip(); return }
            anchor = k; selFrom = k; selTo = k           // tap inside a phrase: just that word
        } else {
            selFrom = minOf(anchor, k); selTo = maxOf(anchor, k)
        }
        val text = lines[line].text
        val t = wordRegex.findAll(text).toList()
        val shown = text.substring(t[selFrom].range.first, t[selTo].range.last + 1)
        showTip(view, spanEnd, shown, found.firstOrNull { it.second.first() == selFrom && it.second.last() == selTo }?.first)
        refresh()
    }

    private fun selectPhrase(view: TextView?, offset: Int) {
        val (term, at) = matches(lines[selLine].text).firstOrNull { selFrom in it.second } ?: return
        selFrom = at.first(); selTo = at.last(); anchor = selFrom
        val text = lines[selLine].text
        val t = wordRegex.findAll(text).toList()
        showTip(view, offset, text.substring(t[selFrom].range.first, t[selTo].range.last + 1), term)
        refresh()
    }

    private fun showTip(view: TextView?, offset: Int, shown: String, term: Term?) {
        tip?.dismiss()
        val phrase = norm(shown).replace(Regex("\\s+"), " ")
        val key = when {
            term != null -> term.lemma
            ' ' in phrase -> phrase
            else -> forms(phrase).firstOrNull { saved.has(it) || definitions(it).isNotEmpty() || portuguese(it).isNotEmpty() } ?: phrase
        }
        val old = saved.optJSONObject(key)
        val meaning = listOf(term?.translation ?: "", portuguese(key), old?.optString("def") ?: "", definitions(key))
            .filter { it.isNotBlank() }.distinct().joinToString("\n")
        val box = column().apply {
            background = round(surface).apply { setStroke(dp(1), blue) }
            setPadding(dp(14), dp(12), dp(14), dp(14))
        }
        val width = resources.displayMetrics.widthPixels - dp(24)
        fun save(n: Int) {
            put("words", key, JSONObject().put("def", old?.optString("def")?.ifBlank { null } ?: meaning).put("level", n)
                .put("lesson", this@MainActivity.key).put("at", System.currentTimeMillis()))
            saved = merged()
            closeTip()
            toast(if (n == 0) "Ignored “$key”" else "Saved “$key” at level $n")
        }
        tipRedo = { showTip(view, offset, shown, term) }
        if (view == null) {                                     // Lithium theme: compact card by the word, or the full sheet from the bottom
            val here = if (selFrom == selTo) matches(lines[selLine].text).firstOrNull { selFrom in it.second }?.first else null
            readerLookup(shown, meaning, old?.optInt("level", 1), here, { n -> save(n) }, { selectPhrase(null, offset) })
            return
        }
        if (!tipFull) {                                         // compact: word, short meaning, five levels, right by the word
            box.setPadding(dp(12), dp(8), dp(12), dp(4))
            compactTip(box, shown, meaning, old?.optInt("level", 1), ink, muted, { solid(it) }, { save(it) }, { tipFull = true; tipRedo?.invoke() }, { closeTip() })
            placeTip(view, offset, box, width)
            return
        }
        box.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label(shown, 21f, ink).apply { typeface = Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(label("Less ⌃", 13f, muted).apply { setPadding(dp(10), dp(6), dp(10), dp(6)); setOnClickListener { tipFull = false; tipRedo?.invoke() } })
            addView(label("✕", 18f, muted).apply { setPadding(dp(6), dp(4), 0, dp(4)); setOnClickListener { closeTip() } })
        })
        val meaningView = label(meaning.ifEmpty { "No definition found. Tap another word to extend." }, 16f, ink).apply { setPadding(0, dp(6), 0, dp(12)) }
        meaningView.measure(View.MeasureSpec.makeMeasureSpec(width - dp(24), View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val tall = (resources.displayMetrics.heightPixels * 0.34f).toInt()
        box.addView(ScrollView(this).apply { addView(meaningView) }, LinearLayout.LayoutParams(-1, meaningView.measuredHeight.coerceIn(dp(110), tall)))
        // round level buttons with a little space between them
        box.addView(LinearLayout(this).apply {
            (1..5).forEach { n ->
                val current = old?.optInt("level", 1) == n
                addView(SquareText(this@MainActivity).apply {
                    text = if (current) "$n ✓" else "$n"
                    textSize = 17f; setTextColor(if (n <= 2) Color.BLACK else ink)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL; setColor(solid(n))
                        if (current) setStroke(dp(2), ink)
                    }
                    setOnClickListener { save(n) }
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(5), dp(4), dp(5), dp(4)) })
            }
        })
        box.addView(label(if (old?.optInt("level", 1) == 0) "Ignored ✓" else "Ignore", 15f, muted).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(12), 0, dp(12))
            background = round(page, 10).apply { setStroke(dp(1), edge) }
            setOnClickListener { save(0) }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val phraseHere = if (selFrom == selTo) matches(lines[selLine].text).firstOrNull { selFrom in it.second }?.first else null
        if (phraseHere != null) box.addView(label("Phrase: ${phraseHere.parts.joinToString(" ")} ›", 14f, blue).apply {
            setPadding(0, dp(10), 0, dp(4)); setOnClickListener { selectPhrase(view, offset) }
        })
        placeTip(view, offset, box, width)
    }

    // the lookup opens below the tapped line, or above it when there is no room
    private fun placeTip(view: TextView, offset: Int, box: LinearLayout, width: Int) {
        box.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val layout = view.layout ?: return
        val line = layout.getLineForOffset(offset)
        val at = IntArray(2).also { view.getLocationInWindow(it) }
        var y = at[1] + view.totalPaddingTop + layout.getLineBottom(line) + dp(6)
        if (y + box.measuredHeight > window.decorView.height)
            y = at[1] + view.totalPaddingTop + layout.getLineTop(line) - box.measuredHeight - dp(30)
        tip = PopupWindow(box, width, -2).apply { showAtLocation(window.decorView, Gravity.NO_GRAVITY, dp(12), maxOf(y, dp(8))) }
    }

    // the short meaning: the translation and the first sense with its example
    private fun compactMeaning(m: String): String {
        val seen = HashSet<String>()
        return m.split("\n\n").first().lines().map { it.trim().removePrefix("• ") }.filter { it.isNotBlank() && seen.add(it) }.joinToString("\n")
    }

    // the compact lookup, shared by every theme: word, short meaning, five level buttons
    private fun compactTip(box: LinearLayout, shown: String, meaning: String, level: Int?, ink: Int, muted: Int,
                           fill: (Int) -> Int, save: (Int) -> Unit, more: () -> Unit, close: () -> Unit, face: Typeface? = null) {
        box.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label(shown, 18f, ink).apply { typeface = face ?: Typeface.DEFAULT_BOLD; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(label("More ⌄", 13f, muted).apply { contentDescription = "Show the full lookup"; setPadding(dp(10), dp(4), dp(10), dp(4)); setOnClickListener { more() } })
            addView(label("✕", 17f, muted).apply { contentDescription = "Close"; setPadding(dp(6), dp(4), 0, dp(4)); setOnClickListener { close() } })
        })
        val mv = label(compactMeaning(meaning).ifEmpty { "No definition found. Tap another word to extend." }, 14f, ink).apply { setPadding(0, dp(2), 0, dp(8)) }
        mv.measure(View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.widthPixels - dp(48), View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        box.addView(ScrollView(this).apply { addView(mv) }, LinearLayout.LayoutParams(-1, mv.measuredHeight.coerceAtMost(dp(120))))
        box.addView(LinearLayout(this).apply {
            (1..5).forEach { n ->
                val cur = level == n
                addView(FrameLayout(this@MainActivity).apply {
                    addView(TextView(this@MainActivity).apply {
                        text = if (cur) "$n ✓" else "$n"
                        textSize = 15f; setTextColor(if (n <= 2) Color.BLACK else ink); gravity = Gravity.CENTER
                        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fill(n)); if (cur) setStroke(dp(2), ink) }
                        contentDescription = "Level $n"
                        setOnClickListener { save(n) }
                    }, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
                }, LinearLayout.LayoutParams(0, dp(46), 1f))
            }
        })
    }

    private class Src(val tree: Uri, val id: String, val at: Long)
    private val reserved = listOf("terms", "audios", "audio", "textfiles", "textfile", "text", "texts", "subtitles", "transcripts")

    private fun plain(n: String) = n.lowercase().filter { it.isLetterOrDigit() }

    private fun dirNamed(kids: List<Doc>, vararg names: String) = kids.firstOrNull { it.dir && plain(it.name) in names }

    // Folder/Audios + Folder/Text-files; folders without Audios keep MP3s and text side by side
    private fun layout(folderId: String, root: Uri = tree!!): Pair<List<Doc>, List<Doc>> {
        val kids = children(folderId, root)
        val textDirs = kids.filter { it.dir && plain(it.name) in listOf("textfiles", "textfile", "text", "texts", "subtitles", "transcripts") }
        val texts = kids.filter { !it.dir } + textDirs.flatMap { children(it.id, root) }
        val audios = dirNamed(kids, "audios", "audio") ?: return kids.filter { !it.dir && it.name.endsWith(".mp3", true) } to texts
        return children(audios.id, root).filter { !it.dir && it.name.endsWith(".mp3", true) } to texts
    }

    private fun browse() {
        keepLibraryPlace()
        posCache = null; wordCounts = null; libToken++            // fresh numbers for this screen
        tree = mainTree
        val body = column().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val title = (if (tab == 1) openList?.third else null)
            ?: (if (tab == 0 && homeView == 1) "Continue Studying" else if (tab == 0 && homeView == 2) "My History" else if (tab == 0 && homeView == 3) "Library" else null)
            ?: listOf("Home", "Playlist", "Vocabulary", "Stats", "Settings")[tab]
        when (tab) {
            0 -> home(body)
            1 -> playlist(body)
            2 -> vocabulary(body)
            3 -> stats(body)
            else -> {
                card(body, R.drawable.ic_vocab, "Import", "Merge a backup file", "") {
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*"), 3)
                }
                card(body, R.drawable.ic_vocab, "Export", "Data or stats", "") { exportDialog() }
                card(body, R.drawable.ic_cap, "Folder",
                    if (folders().isEmpty()) "Single folder" else "Single folder + ${folders().size} playlist folders", "") { folderDialog() }
                card(body, R.drawable.ic_settings, "Text settings", "${fonts[fontIndex()].first} · size ${prefs.getInt("size", 24)} · Midnight spacing ${"%.2f".format(midnightSpacing())}×", "") { fontDialog() }
                card(body, R.drawable.ic_stats, "Daily goal", "${goalMinutes()} minutes of listening per day", "") { goalDialog() }
                card(body, R.drawable.ic_settings, "Theme", themes[chosenTheme] + (if (chosenTheme == 3) " · text settings are under Aa in the lesson" else " · JSON and TXT lessons always use Lithium"), "") { themeDialog() }
                card(body, R.drawable.ic_book, "About Companion", "Version $appVersion · what the app does", "") { aboutDialog() }
            }
        }
        val root = column()
        val titleView = label(title, 26f, ink).apply { typeface = Typeface.DEFAULT_BOLD }
        if (tab == 0 && homeView == 0 && tree != null) {
            root.addView(LinearLayout(this).apply {                       // Home: title on the left, History and Library chips on the right
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), dp(18), dp(18), dp(8))
                addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
                addView(headerChips())
            })
        } else {
            root.addView(titleView.apply { setPadding(dp(18), dp(18), dp(18), dp(8)) })
        }
        val content = if (tab == 0 && homeView == 3 && tree != null) library() else ScrollView(this).apply { addView(body) }
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(View(this).apply { setBackgroundColor(edge) }, LinearLayout.LayoutParams(-1, dp(1)))
        val icons = listOf(R.drawable.ic_nav_home, R.drawable.ic_nav_playlist, R.drawable.ic_nav_vocab, R.drawable.ic_nav_stats, R.drawable.ic_nav_settings)
        root.addView(row(*icons.mapIndexed { i, res ->
            column().apply {
                contentDescription = listOf("Home", "Playlist", "Vocabulary", "Stats", "Settings")[i]
                gravity = Gravity.CENTER_HORIZONTAL
                // bold icon; the active tab sits on a soft green pill
                addView(icon(res, if (i == tab) green else muted).apply {
                    background = ripple(round(if (i == tab) soft else Color.TRANSPARENT, 16), 16)
                    setPadding(dp(16), dp(4), dp(16), dp(4))
                }, LinearLayout.LayoutParams(dp(56), dp(32)).apply { topMargin = dp(12); bottomMargin = dp(12) })
                setOnClickListener { if (i == 1 && tab == 1) openList = null; if (i == 0) homeView = 0; tab = i; browse() }
            }
        }.toTypedArray()))
        paint(root)
        setContentView(root)
    }

    private fun home(body: LinearLayout) {
        if (tree == null) {
            card(body, R.drawable.ic_cap, "Lessons folder", "Choose it to start", "") {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 1)
            }
            return
        }
        if (homeView != 0) {                                     // one section on its own page
            card(body, R.drawable.ic_home, "Home", "Go back", "Back") { homeView = 0; browse() }
            val all = studyList(homeView == 2)
            if (all.isEmpty()) body.addView(label(if (homeView == 2) "No finished lessons yet." else "Nothing in progress.", 14f, muted))
            for ((k, e) in all) studyCard(body, k, e)
            return
        }
        val goal = goalMinutes()
        val done = todayMs() / 60000
        body.addView(LinearLayout(this).apply {                  // top line: today + goal minutes, thin bar under it
            gravity = Gravity.CENTER_VERTICAL
            addView(label("Today", 14f, muted), LinearLayout.LayoutParams(0, -2, 1f))
            addView(label("$done / $goal min", 14f, green).apply { typeface = Typeface.DEFAULT_BOLD })
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        body.addView(bar(minOf(100L, done * 100 / goal).toInt()), LinearLayout.LayoutParams(-1, dp(8)))

        val going = studyList(false)                             // Continue Studying: newest as the big card, then 5 more (6 at most)
        if (going.isEmpty()) {
            body.addView(label("Lessons you start will wait here.", 14f, muted).apply { setPadding(0, dp(22), 0, dp(10)) })
        } else {
            val (k0, e0) = going.first()
            val queued0 = e0.getJSONArray("folder").optJSONArray(0)?.optString(1) == "Playlists"
            val hero = column().apply {
                background = ripple(GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.parseColor("#1F6F52"), Color.parseColor("#12332A"))).apply { cornerRadius = dp(24).toFloat() }, 24)
                setPadding(dp(22), dp(22), dp(22), dp(22))
                setOnClickListener { openSaved(e0, queued0) }
                setOnLongClickListener { forget(k0, e0.getString("name")); true }
            }
            hero.addView(label("Pick up where you left off", 12f, Color.parseColor("#A8E6CD")))
            hero.addView(label(e0.optString("title").ifEmpty { stemOf(e0.getString("name")) }, 26f, Color.parseColor("#EEF5F1")).apply {
                typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(6), 0, dp(4))
            })
            hero.addView(label("${k0.substringBeforeLast('/', "Lesson").substringAfterLast('/')} · ${progressOf(k0)}% ${if (e0.getString("name").endsWith(".json", true)) "read" else "listened"}", 13f, Color.parseColor("#BFE9D8")).apply { setPadding(0, 0, 0, dp(14)) })
            hero.addView(bar(progressOf(k0)), LinearLayout.LayoutParams(-1, dp(8)))
            hero.addView(label("Resume", 15f, Color.parseColor("#06231A")).apply {
                typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                background = round(green, 14)
                setOnClickListener { openSaved(e0, queued0) }
            }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(18) })
            body.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16); bottomMargin = dp(22) })

            val more = going.drop(1).take(5)
            if (more.isNotEmpty()) {
                body.addView(LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(label("Also in progress", 13f, muted), LinearLayout.LayoutParams(0, -2, 1f))
                    if (going.size > 6) addView(label("See all (${going.size})", 13f, green).apply {
                        typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                        background = round(soft, 22); setPadding(dp(14), 0, dp(14), 0)
                        setOnClickListener { homeView = 1; browse() }
                    }, LinearLayout.LayoutParams(-2, dp(36)))
                }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
                for ((k, e) in more) {
                    val queued = e.getJSONArray("folder").optJSONArray(0)?.optString(1) == "Playlists"
                    val rowView = column().apply {
                        setPadding(0, dp(12), 0, dp(12))
                        setOnClickListener { openSaved(e, queued) }
                        setOnLongClickListener { forget(k, e.getString("name")); true }
                    }
                    rowView.addView(label(e.optString("title").ifEmpty { stemOf(e.getString("name")) }, 15f, ink).apply { typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, dp(7)) })
                    rowView.addView(bar(progressOf(k)), LinearLayout.LayoutParams(-1, dp(8)))
                    body.addView(rowView)
                    body.addView(View(this).apply { setBackgroundColor(edge) }, LinearLayout.LayoutParams(-1, dp(1)))
                }
            }
        }
    }

    private fun progressOf(k: String): Int {
        val pos = posAll().optJSONObject(k)
        val length = pos?.optInt("dur") ?: 0
        return if (pos?.optBoolean("done") == true) 100 else if (length > 0) ((pos?.optInt("ms") ?: 0) * 100L / length).toInt() else 0
    }

    // Home header: two small chips on the right of the title. They open My History and Library on their own pages.
    private fun headerChips(): LinearLayout {
        fun chip(text: String, tap: () -> Unit) = label(text, 13f, green).apply {
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            background = ripple(round(soft, 22).apply { setStroke(dp(1), Color.parseColor("#2F4A3F")) }, 22)
            setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener { tap() }
        }
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(chip("My History") { homeView = 2; browse() }, LinearLayout.LayoutParams(-2, dp(40)).apply { rightMargin = dp(8) })
            addView(chip("Library") {
                libAt = 0; libTop = 0; libList = null                  // opened from Home: start at the top
                homeView = 3; browse()
            }, LinearLayout.LayoutParams(-2, dp(40)))
        }
    }

    // ---- Library: every lesson from the lessons folder and the playlist folders, merged into one list
    private class Item(val doc: Doc, val folder: List<Pair<String, String>>, val root: Uri, val plain: Boolean, val title: String = "")
    private var libItems: Pair<String, List<Item>>? = null       // last scan and the folders it came from, shown while rescanning
    private var libList: ListView? = null
    private var libAt = 0                                       // where the list was scrolled to
    private var libTop = 0

    private fun keepLibraryPlace() {
        val l = libList?.takeIf { it.isAttachedToWindow && it.count > it.headerViewsCount } ?: return
        libAt = l.firstVisiblePosition
        libTop = (l.getChildAt(0)?.top ?: 0) - l.paddingTop
    }

    // walks every folder. Runs off the main thread. A file reached twice (a playlist folder inside the lessons folder) is listed once.
    private fun scanLessons(main: Uri, playlistFolders: List<String>): List<Item> {
        val out = mutableListOf<Item>()
        val files = HashSet<String>()
        val visited = HashSet<String>()
        fun walk(root: Uri, id: String, folder: List<Pair<String, String>>, playlist: Boolean, depth: Int) {
            if (depth > 12 || !visited.add("$root|$id")) return
            try {
                val (audios, texts) = layout(id, root)
                val paired = HashSet<String>()                   // text files that belong to an audio
                for (d in audios) {
                    val text = pickText(d, texts, root)
                    text?.let { paired.add(it.id) }
                    if (files.add("${root.authority}|${d.id}"))
                        out.add(Item(d, folder, root, isPlain(text), text?.takeIf { it.name.endsWith(".json", true) }?.let { info(it, root).book } ?: ""))
                }
                for (t in texts) {                               // a book needs no audio
                    if (t.id in paired || !t.name.endsWith(".json", true)) continue
                    val title = info(t, root).book ?: continue
                    if (files.add("${root.authority}|${t.id}")) out.add(Item(t, folder, root, true, title))
                }
                for (dir in children(id, root).filter { it.dir && plain(it.name) !in reserved }) {
                    // same folder chains as before, so saved progress is found again
                    val chain = if (playlist && depth == 0) listOf(folder[0], dir.id to dir.name) else folder + (dir.id to dir.name)
                    walk(root, dir.id, chain, playlist, depth + 1)
                }
            } catch (e: Exception) { }                           // one bad folder must not hide the others
        }
        walk(main, DC.getTreeDocumentId(main), listOf(DC.getTreeDocumentId(main) to "Lessons"), false, 0)
        for (saved in playlistFolders) try {
            val root = Uri.parse(saved)
            val id = DC.getTreeDocumentId(root)
            walk(root, id, listOf(id to "Playlists", id to folderName(root)), true, 0)
        } catch (e: Exception) { }
        return out
    }

    // The page appears at once, with the last scan if there is one; the folders are read again in the background.
    private fun library(): ListView {
        val main = mainTree!!
        val lists = folders()
        val from = "$main $lists"
        val token = libToken
        var items = libItems?.takeIf { it.first == from }?.second
        val head = column()
        card(head, R.drawable.ic_home, "Home", "Go back", "Back") { homeView = 0; browse() }
        val status = label("", 14f, muted).apply { setPadding(0, 0, 0, dp(10)) }
        head.addView(status)
        fun describe() {
            val n = items?.size
            status.text = when (n) { null -> "Loading…"; 0 -> "No lessons found."; 1 -> "1 lesson"; else -> "$n lessons" }
        }
        val rows = object : BaseAdapter() {
            override fun getCount() = items?.size ?: 0
            override fun getItem(i: Int) = items!![i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, old: View?, parent: ViewGroup): View {
                val box = (old as? LinearLayout)?.apply { removeAllViews() } ?: column()
                val e = items!![i]
                lessonCard(box, path(e.folder, e.doc.name), e.doc.name, e.plain, {}, e.title) {
                    keepLibraryPlace()
                    tree = e.root; fromPlaylist = false; openLesson(e.doc, e.folder)
                }
                return box
            }
        }
        val view = ListView(this).apply {
            divider = null
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            setPadding(dp(18), dp(8), dp(18), dp(8)); clipToPadding = false
            addHeaderView(head, null, false)
            adapter = rows
            if (items != null) setSelectionFromTop(libAt, libTop)
        }
        libList = view
        describe()
        Thread {
            val found = scanLessons(main, lists)
            runOnUiThread {
                if (token != libToken || isFinishing) return@runOnUiThread
                fun same(a: List<Item>, b: List<Item>) = a.size == b.size &&
                    a.indices.all { a[it].root == b[it].root && a[it].doc.id == b[it].doc.id && a[it].doc.name == b[it].doc.name && a[it].plain == b[it].plain && a[it].title == b[it].title }
                libItems = from to found
                if (items?.let { same(it, found) } != true) { items = found; rows.notifyDataSetChanged(); describe() }
            }
        }.start()
        return view
    }

    // ---- opening a lesson: the screen answers at once, the slow parts run in the background
    private class Pre(val audioId: String, val folderId: String, val layout: Pair<List<Doc>, List<Doc>>?,
                      val textName: String?, val raw: String?, val player: MediaPlayer?)
    private var pre: Pre? = null
    private var opening = false
    private var openToken = 0

    private fun newPlayer(audio: Doc, root: Uri, seekMs: Int) = MediaPlayer().apply {
        setAudioAttributes(Playback.attributes)
        setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)   // keeps the CPU awake while it plays
        setDataSource(this@MainActivity, uri(audio, root))
        prepare()
        if (seekMs > 0) seekTo(seekMs)
    }

    // folder listing, text file and audio are loaded at the same time, off the main thread
    private fun prefetch(audio: Doc, folder: List<Pair<String, String>>, root: Uri): Pre {
        val folderId = folder.last().first
        var player: MediaPlayer? = null
        val audioJob = Thread {
            try { player = newPlayer(audio, root, prefs.obj("pos").optJSONObject(path(folder, audio.name))?.optInt("ms") ?: 0) } catch (e: Throwable) { player = null }
        }.apply { start() }
        var lay: Pair<List<Doc>, List<Doc>>? = null
        var textName: String? = null
        var raw: String? = null
        try {
            lay = layout(folderId, root)
            val text = pickText(audio, lay.second, root)
            if (text != null) {
                textName = text.name
                raw = contentResolver.openInputStream(uri(text, root))!!.bufferedReader().use { it.readText() }
            }
        } catch (e: Throwable) { raw = null }
        audioJob.join()
        return Pre(audio.id, folderId, lay, textName, raw, player)
    }

    // While a lesson opens, an invisible cover over the current screen swallows taps. Only if opening takes more
    // than 0.3 s does the cover turn into the loading screen.
    private var openingCover: View? = null
    private var openingReveal: Runnable? = null

    private fun showOpening(name: String) {
        hideOpening()
        val cover = column().apply { gravity = Gravity.CENTER; setPadding(dp(32), 0, dp(32), 0); isClickable = true }
        (window.decorView as ViewGroup).addView(cover, ViewGroup.LayoutParams(-1, -1))
        openingCover = cover
        openingReveal = Runnable {
            cover.setBackgroundColor(page)
            cover.addView(ProgressBar(this).apply { indeterminateTintList = ColorStateList.valueOf(green) }, LinearLayout.LayoutParams(dp(44), dp(44)))
            cover.addView(label(name, 16f, ink).apply { gravity = Gravity.CENTER; setPadding(0, dp(18), 0, 0) })
        }.also { handler.postDelayed(it, 300) }
    }

    private fun hideOpening() {
        openingReveal?.let { handler.removeCallbacks(it) }
        openingReveal = null
        openingCover?.let { (it.parent as? ViewGroup)?.removeView(it) }
        openingCover = null
    }

    private fun openLesson(audio: Doc, folder: List<Pair<String, String>>) {
        if (opening) return                                      // a second tap while one is opening does nothing
        if (audio.name.endsWith(".json", true)) { openBook(audio, folder); return }   // a book without audio
        val root = tree ?: return
        opening = true
        val token = ++openToken
        showOpening(stemOf(audio.name))
        Thread {
            val ready = prefetch(audio, folder, root)
            runOnUiThread {
                if (token != openToken || isFinishing || isDestroyed) { ready.player?.release(); return@runOnUiThread }
                opening = false
                hideOpening()
                tree = root
                pre = ready
                lesson(audio, folder)
                pre = null
            }
        }.start()
    }

    // ---- books: a JSON file with "sections", each with a title and its paragraphs. Shown one chapter at a time.
    private fun parseBook(raw: String): Book? = try {
        val o = JSONObject(raw.removePrefix("\uFEFF"))
        val sections = o.getJSONArray("sections")
        val space = Regex("\\s+")
        val dash = Regex("\\s[-–—]|[–—]\\s")
        val chapters = (0 until sections.length()).mapNotNull { i ->
            val c = sections.getJSONObject(i)
            val list = c.optBoolean("list")
            val from = c.getJSONArray("paras")
            val paras = mutableListOf<String>()
            for (j in 0 until from.length()) {
                val t = from.getString(j).replace(space, " ").trim()
                if (t.isEmpty()) continue
                // in a glossary, a line with no dash is the rest of the entry above it
                if (list && paras.isNotEmpty() && !dash.containsMatchIn(t)) paras[paras.lastIndex] = paras.last() + " " + t
                else paras.add(t)
            }
            if (paras.isEmpty()) null else Chapter(c.optString("title").ifBlank { "Chapter ${i + 1}" }, list, paras)
        }
        if (chapters.isEmpty()) null else Book(o.optString("title"), chapters)
    } catch (e: org.json.JSONException) { null }

    // puts the chapter in front as the lesson's text
    private fun loadChapter(b: Book, n: Int) {
        b.at = n.coerceIn(0, b.chapters.lastIndex)
        lines = b.chapters[b.at].paras.map { Line(-1, Int.MAX_VALUE, it) }
    }

    // the chapter and place where this book was left
    private fun resumeBook(b: Book): Int {
        val pos = prefs.obj("pos").optJSONObject(key)
        loadChapter(b, pos?.optInt("chapter") ?: 0)
        return pos?.optInt("offset", -1) ?: -1
    }

    // the last few books opened, ready to show again. Emptied whenever the folder caches are.
    private val openedBooks = object : LinkedHashMap<String, Book>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Book>?) = size > 5
    }

    private fun openBook(doc: Doc, folder: List<Pair<String, String>>) {
        val root = tree ?: return
        val ck = "$root|${doc.id}"
        openedBooks[ck]?.let { showBook(it, doc, folder, root); return }
        opening = true
        val token = ++openToken
        showOpening(stemOf(doc.name))
        Thread {
            val found = try { parseBook(contentResolver.openInputStream(uri(doc, root))!!.bufferedReader().use { it.readText() }) } catch (e: Throwable) { null }
            runOnUiThread {
                if (token != openToken || isFinishing || isDestroyed) return@runOnUiThread
                opening = false
                hideOpening()
                if (found == null) { tree = root; toast("Can't open this book."); browse(); return@runOnUiThread }
                openedBooks[ck] = found
                showBook(found, doc, folder, root)
            }
        }.start()
    }

    private fun showBook(found: Book, doc: Doc, folder: List<Pair<String, String>>, root: Uri) {
        close()
        tree = root
        book = found
        plainText = true
        key = path(folder, doc.name)
        put("last", "item", entry(doc, folder))
        remember(doc, folder)
        current = -1
        val offset = resumeBook(found)
        val stem = found.title.ifEmpty { stemOf(doc.name) }
        readerText(found.chapters[found.at].title, stem)
        readerScreen(stem, anchor = offset)
        savePosition()
    }

    private fun goChapter(n: Int, atEnd: Boolean = false) {
        val b = book ?: return
        val r = reader ?: return
        if (n !in b.chapters.indices || n == b.at) return
        val forward = n > b.at
        clearSelection(); rHideAll()
        loadChapter(b, n)
        readerText(b.chapters[n].title, b.title.ifEmpty { rStem })
        r.anchorOff = if (atEnd) rText.length - 1 else 0        // sliding back through pages lands on the last one
        r.setContent(rText, rParas)
        rMarksFor = null
        readerSync()
        r.animate().cancel()
        r.translationX = (if (forward) 1 else -1) * r.width * 0.35f   // a short way in, so the text shows at once
        r.post {                                                // runs after the new chapter is laid out
            r.animate().translationX(0f).setDuration(120).setInterpolator(DecelerateInterpolator()).start()
            handler.post { if (reader === r) savePosition() }
        }
    }

    private fun chapterList() {
        val b = book ?: return
        AlertDialog.Builder(this).setTitle("Chapters")
            .setSingleChoiceItems(b.chapters.map { it.title }.toTypedArray(), b.at) { d, i -> d.dismiss(); goChapter(i) }
            .setNegativeButton("Cancel", null).show()
    }

    // shown the first time a book is opened: how to move between chapters
    private fun bookGuide(root: FrameLayout) {
        val box = column().apply {
            gravity = Gravity.CENTER; setPadding(dp(32), dp(32), dp(32), dp(32))
            setBackgroundColor(0xE6000000.toInt()); isClickable = true
        }
        fun line(text: String, size: Float, top: Int) = box.addView(label(text, size, Color.WHITE).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
        line("←  →", 48f, 0)
        line("Slide to turn pages", 22f, 8)
        line("Slide left past the last page for the next chapter, or right past the first page for the previous one.", 15f, 12)
        box.addView(icon(R.drawable.ic_menu, Color.WHITE), LinearLayout.LayoutParams(dp(26), dp(26)).apply { topMargin = dp(28) })
        line("The menu at the top lists all chapters.", 15f, 10)
        box.addView(label("Got it", 16f, Color.BLACK).apply {
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; background = round(Color.WHITE, 24)
            setOnClickListener { prefs.edit().putBoolean("bookGuide", true).apply(); root.removeView(box) }
        }, LinearLayout.LayoutParams(dp(160), dp(48)).apply { topMargin = dp(32) })
        root.addView(box, FrameLayout.LayoutParams(-1, -1))
    }

    // reading progress: how far through the story (the glossary does not count), kept in the same place as audio positions
    private fun saveBook(b: Book) {
        val offset = reader?.anchor() ?: return
        val old = prefs.obj("pos").optJSONObject(key)
        val story = b.chapters.map { c -> if (c.list) 0 else c.paras.sumOf { it.length } }
        val here = b.chapters[b.at]
        var permille = old?.optInt("ms") ?: 0
        if (!here.list) permille = ((story.take(b.at).sum() + minOf(offset, story[b.at])) * 1000L / maxOf(1, story.sum())).toInt()
        val done = old?.optBoolean("done") == true
        put("pos", key, JSONObject().put("chapter", b.at).put("offset", offset).put("ms", maxOf(1, permille)).put("dur", 1000)
            .put("done", done).put("at", System.currentTimeMillis()))
    }

    // the end of the last story chapter was reached
    private fun bookFinished() {
        val pos = prefs.obj("pos").optJSONObject(key) ?: return
        if (pos.optBoolean("done")) return
        put("pos", key, pos.put("done", true))
        markDone()
    }

    private fun path(folder: List<Pair<String, String>>, name: String) = (folder.drop(1).map { it.second } + name).joinToString("/")
    private fun entry(d: Doc, folder: List<Pair<String, String>>) = JSONObject().put("id", d.id).put("name", d.name)
        .put("tree", tree.toString()).put("plain", plainText).put("title", book?.title ?: "")
        .put("folder", JSONArray(folder.map { JSONArray(listOf(it.first, it.second)) })).put("at", System.currentTimeMillis())

    private fun openSaved(e: JSONObject, queued: Boolean, adopt: Boolean = false) {
        val f = e.getJSONArray("folder")
        fromPlaylist = queued
        tree = e.optString("tree").let { if (it.isEmpty() || it == "null") mainTree else Uri.parse(it) }
        val doc = Doc(e.getString("id"), e.getString("name"), false)
        val where = (0 until f.length()).map { f.getJSONArray(it).getString(0) to f.getJSONArray(it).getString(1) }
        if (adopt) lesson(doc, where, adopt) else openLesson(doc, where)
    }

    private fun folders() = JSONArray(prefs.getString("folders", "[]")).let { a -> (0 until a.length()).map { a.getString(it) } }

    private var exportStats = false

    private fun exportDialog() {
        AlertDialog.Builder(this).setTitle("Export")
            .setItems(arrayOf("Data  (words and positions)", "Stats  (time and lessons)")) { _, i ->
                exportStats = i == 1
                val name = if (i == 1) "companion-stats-${dayFormat.format(java.util.Date())}.json" else "companion-data.json"
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/json")
                    .putExtra(Intent.EXTRA_TITLE, name), 2)
            }.setNegativeButton("Cancel", null).show()
    }

    private fun statsFile(): JSONObject {
        flushStats()
        val all = prefs.obj("stats")
        var ms = 0L
        var lessons = 0
        for (k in all.keys()) { ms += all.getJSONObject(k).optLong("ms"); lessons += all.getJSONObject(k).optJSONArray("done")?.length() ?: 0 }
        return JSONObject().put("format", "lore-player-stats")
            .put("summary", JSONObject().put("totalMinutes", ms / 60000).put("lessonsCompleted", lessons))
            .put("stats", all)                                  // per day: ms listened and the lessons finished
    }

    private fun addFolder() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 4)

    private fun folderDialog() {
        AlertDialog.Builder(this).setTitle("Folder")
            .setItems(arrayOf("Single folder", "Multiple folders")) { _, i ->
                if (i == 0) startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 1)
                else if (folders().isEmpty()) addFolder() else foldersWindow()
            }.setNegativeButton("Cancel", null).show()
    }

    // floating window with the folders already in the app; add them one at a time
    private fun foldersWindow() {
        val list = folders()
        val names = list.map { folderName(Uri.parse(it)) }
        val box = column().apply { setPadding(dp(20), dp(8), dp(20), dp(8)) }
        box.addView(label(if (names.isEmpty()) "No folders yet." else "Tap a folder to remove it.", 13f, muted))
        names.forEachIndexed { i, name ->
            box.addView(label("📁  $name", 16f, ink).apply {
                setPadding(0, dp(12), 0, dp(12))
                setOnClickListener { removeFolder(list[i], name) }
            })
        }
        AlertDialog.Builder(this).setTitle("Playlist folders (${names.size})").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Add another folder") { _, _ -> addFolder() }
            .setNegativeButton("Done") { _, _ -> tab = 1; browse() }.show()
    }

    private fun folderName(uri: Uri) = try {
        contentResolver.query(DC.buildDocumentUriUsingTree(uri, DC.getTreeDocumentId(uri)),
            arrayOf(DC.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: Exception) { null } ?: "Unavailable folder"

    private class Pl(val saved: String, val rootName: String, val id: String, val name: String, val episodes: List<Doc>)

    // every playlist in the chosen folders: the folder itself, plus any subfolder that holds episodes
    private fun playlists(): List<Pl> {
        val out = mutableListOf<Pl>()
        for (saved in folders()) {
            val root = Uri.parse(saved)
            tree = root
            val rootId = DC.getTreeDocumentId(root)
            val rootName = folderName(root)
            val lists = listOf(rootId to rootName) + children(rootId)
                .filter { it.dir && plain(it.name) !in reserved }.map { it.id to it.name }
            for ((id, name) in lists) {
                val episodes = layout(id).first
                if (episodes.isEmpty() && (id != rootId || lists.size > 1)) continue
                out.add(Pl(saved, rootName, id, name, episodes))
            }
        }
        tree = mainTree
        return out
    }

    private fun playlist(body: LinearLayout) {
        openList?.let { (listSaved, id, name) ->
            if (listSaved in folders()) { episodesPage(body, listSaved, id, name); return }
            openList = null
        }
        if (folders().isEmpty()) body.addView(label("No playlists yet. In Settings > Folder, choose Multiple folders.", 14f, muted))
        val all = playlists()
        if (all.any { it.episodes.isNotEmpty() })
            card(body, R.drawable.ic_play, "Play all", "Pick playlists · in order or random · repeat", "") { playDialog(all, null) }
        for (p in all) {
            card(body, R.drawable.ic_playlist, p.name, "${p.episodes.size} episodes · hold to remove",
                "", hold = { removeFolder(p.saved, p.rootName) }) {
                openList = Triple(p.saved, p.id, p.name)
                browse()
            }
        }
    }

    // one playlist on its own page: its episodes, with a way back to all playlists
    private fun episodesPage(body: LinearLayout, listSaved: String, id: String, name: String) {
        val root = Uri.parse(listSaved)
        tree = root
        val rootId = DC.getTreeDocumentId(root)
        card(body, R.drawable.ic_playlist, "All playlists", "Go back", "Back") { openList = null; browse() }
        val (episodes, episodeTexts) = layout(id)
        if (episodes.isEmpty()) body.addView(label("No episodes in this playlist.", 14f, muted))
        else card(body, R.drawable.ic_play, "Play all", "This playlist · in order or random · repeat", "") { playDialog(playlists(), listSaved to id) }
        val folder = listOf(rootId to "Playlists", id to name)
        for (d in episodes) lessonCard(body, path(folder, d.name), d.name, isPlain(pickText(d, episodeTexts)), {}) {
            tree = root; fromPlaylist = true; openLesson(d, folder)
        }
        tree = mainTree
    }

    // ---- Play all: choose playlists, order and how many times each audio plays, then run them as one queue

    private fun heading(title: String, hint: String? = null) = column().apply {
        setPadding(0, dp(18), 0, dp(8))
        addView(label(title.uppercase(), 11f, muted).apply { typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.08f })
        hint?.let { addView(label(it, 12f, muted).apply { setPadding(0, dp(2), 0, 0) }) }
    }

    // only = the playlist to tick at the start (its folder and id); null ticks them all
    private fun playDialog(everything: List<Pl>, only: Pair<String, String>?) {
        val all = everything.filter { it.episodes.isNotEmpty() }
        if (all.isEmpty()) { toast("No audios to play yet."); return }
        var random = prefs.getInt("playOrder", 0) == 1
        var times = prefs.getInt("playTimes", 1).coerceIn(1, 20)
        val body = column().apply { setPadding(dp(20), dp(8), dp(20), dp(4)) }

        // playlists: "All playlists" ticks or clears every one, and follows them when they are ticked by hand
        fun checkBox(text: String, on: Boolean) = CheckBox(this).apply {
            this.text = text; textSize = 15f; setTextColor(ink); isChecked = on
            buttonTintList = ColorStateList.valueOf(green)
            setPadding(dp(8), dp(10), dp(8), dp(10))
        }
        val boxes = all.map { p -> checkBox("${p.name} · ${p.episodes.size} audios", only == null || (p.saved to p.id) == only) }
        val allBox = checkBox("All playlists · ${all.sumOf { it.episodes.size }} audios", boxes.all { it.isChecked })
        var syncing = false
        allBox.setOnCheckedChangeListener { _, on -> if (!syncing) { syncing = true; boxes.forEach { it.isChecked = on }; syncing = false } }
        boxes.forEach { b -> b.setOnCheckedChangeListener { _, _ -> if (!syncing) { syncing = true; allBox.isChecked = boxes.all { it.isChecked }; syncing = false } } }
        body.addView(heading("Playlists"))
        body.addView(allBox)
        boxes.forEach { body.addView(it) }

        body.addView(heading("Order"))
        body.addView(segmented(listOf("In order", "Random"), { if (random) 1 else 0 }) { random = it == 1 })

        // repeat: how many times each audio plays before the next one starts
        body.addView(heading("Repeat each audio", "It plays this many times, then the next audio starts"))
        val timesValue = label("", 16f, ink).apply { typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER }
        fun showTimes() { timesValue.text = if (times == 1) "Once" else "$times times" }
        fun stepper(text: String, delta: Int) = label(text, 18f, green).apply {
            gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD; background = round(soft, 12)
            setOnClickListener { times = (times + delta).coerceIn(1, 20); showTimes() }
        }
        showTimes()
        body.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(stepper("−", -1), LinearLayout.LayoutParams(dp(56), dp(44)))
            addView(timesValue, LinearLayout.LayoutParams(0, -2, 1f))
            addView(stepper("+", 1), LinearLayout.LayoutParams(dp(56), dp(44)))
        })

        val dialog = AlertDialog.Builder(this).setTitle("Play all")
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("Cancel", null).setPositiveButton("Play", null).create()
        dialog.window?.setBackgroundDrawable(round(surface, 20))
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {      // set here so an empty choice keeps the dialog open
            val chosen = all.filterIndexed { i, _ -> boxes[i].isChecked }
            if (chosen.isEmpty()) { toast("Choose at least one playlist."); return@setOnClickListener }
            prefs.edit().putInt("playOrder", if (random) 1 else 0).putInt("playTimes", times).apply()
            dialog.dismiss()
            startQueue(chosen, random, times)
        }
    }

    private fun startQueue(chosen: List<Pl>, random: Boolean, times: Int) {
        val items = chosen.flatMap { p ->
            val root = Uri.parse(p.saved)
            val folder = listOf(DC.getTreeDocumentId(root) to "Playlists", p.id to p.name)
            p.episodes.map { QueueItem(it, root, folder) }
        }
        if (items.isEmpty()) { toast("No audios in the selected playlists."); return }
        Playback.queue = if (random) items.shuffled() else items      // shuffled once, so every audio plays exactly once
        Playback.random = random
        Playback.times = times
        playQueueAt(0)
    }

    // open the audio at this place in the queue and start it; an audio that can't be opened is skipped
    private fun playQueueAt(start: Int) {
        val q = Playback.queue ?: return
        for (i in start until q.size) {
            Playback.queueAt = i
            Playback.round = 1
            tree = q[i].tree
            fromPlaylist = false
            if (lesson(q[i].audio, q[i].folder, viaQueue = true)) { toggle(); return }
        }
        Playback.release()
        toast("Can't open the audios of this queue.")
        browse()
    }

    // the audio reached its end: play it again, or move on once it has played the chosen number of times
    private fun queueEnded() {
        val q = Playback.queue ?: return
        if (Playback.round < Playback.times) {
            Playback.round++
            Playback.subtitle = baseSubtitle + queueSuffix()
            clearSelection(); current = -1
            if (shown) { refresh(); list?.setSelection(0); reader?.toStart() }
            try { player?.seekTo(0) } catch (e: IllegalStateException) { return }
            Playback.play(this)
            showPlay(Playback.playing)
            showQueueInfo()
            return
        }
        markDone()                                              // counts once, after the last play
        Playback.ended()
        if (Playback.queueAt + 1 < q.size) {
            Playback.stayAwake(this)
            val next = Playback.queueAt + 1
            handler.post { playQueueAt(next) }
        } else {
            Playback.queue = null
            showQueueInfo()
            toast("Play all finished")
        }
    }

    private fun queueSuffix() = if (Playback.queue != null && Playback.times > 1) " · ${Playback.round}/${Playback.times}" else ""

    private fun showQueueInfo() {
        val q = Playback.queue
        queueLabel?.text = if (q == null) "" else "Audio ${Playback.queueAt + 1} of ${q.size}" +
            (if (Playback.times > 1) " · play ${Playback.round} of ${Playback.times}" else "") +
            (if (Playback.random) " · random" else " · in order")
    }

    private fun removeFolder(saved: String, name: String) {
        AlertDialog.Builder(this).setTitle("Remove “$name”?").setMessage("The files stay on your phone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove") { _, _ ->
                prefs.edit().putString("folders", JSONArray(folders() - saved).toString()).apply()
                if (openList?.first == saved) openList = null
                if (tab == 4) foldersWindow() else browse()
            }.show()
    }

    private var range = 0                                       // 0 week, 1 month, 2 year

    private fun minutes(ms: Long) = ms / 60000
    private fun duration(ms: Long) = minutes(ms).let { if (it >= 60) "${it / 60}h ${it % 60}m" else "${it}m" }

    private fun panel(vararg views: View, pad: Int = 16) = column().apply {
        background = round(surface).apply { setStroke(dp(1), edge) }
        setPadding(dp(pad), dp(pad - 2), dp(pad), dp(pad - 2))
        views.forEach { addView(it) }
    }

    private fun stats(body: LinearLayout) {
        flushStats()
        val all = prefs.obj("stats")
        val cal = java.util.Calendar.getInstance()
        val todayKey = dayFormat.format(cal.time)
        body.addView(row(*listOf("Week", "Month", "Year").mapIndexed { i, name ->
            label(name, 14f, if (i == range) green else ink).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(12), 0, dp(12))
                background = round(if (i == range) soft else page, 22).apply { setStroke(dp(1), if (i == range) green else edge) }
                setOnClickListener { range = i; browse() }
            }
        }.toTypedArray()))
        val first = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, -6) }
        val from = when (range) { 0 -> dayFormat.format(first.time); 1 -> todayKey.take(8) + "01"; else -> todayKey.take(4) + "-01-01" }
        var ms = 0L
        var lessons = 0
        for (k in all.keys()) if (k >= from && k <= todayKey) {
            ms += all.getJSONObject(k).optLong("ms")
            lessons += all.getJSONObject(k).optJSONArray("done")?.length() ?: 0
        }
        fun big(t: String, v: String) = panel(label(t, 12f, muted), label(v, 26f, ink).apply { typeface = Typeface.DEFAULT_BOLD }, pad = 14)
        body.addView(row(big("Time", duration(ms)), big("Lessons", lessons.toString())).apply { setPadding(0, dp(12), 0, dp(12)) })
        (0 until 2).forEach { i -> ((body.getChildAt(body.childCount - 1)) as LinearLayout).getChildAt(i).layoutParams =
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(if (i == 1) 5 else 0); marginEnd = dp(if (i == 0) 5 else 0) } }
        val (streak, bestStreak) = goalStreaks(all)
        body.addView(row(big("Goal streak", if (streak == 1) "1 day" else "$streak days"), big("Best streak", if (bestStreak == 1) "1 day" else "$bestStreak days")).apply { setPadding(0, 0, 0, dp(12)) })
        (0 until 2).forEach { i -> ((body.getChildAt(body.childCount - 1)) as LinearLayout).getChildAt(i).layoutParams =
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(if (i == 1) 5 else 0); marginEnd = dp(if (i == 0) 5 else 0) } }
        // calendar for this month
        val month = java.util.Calendar.getInstance().apply { set(java.util.Calendar.DAY_OF_MONTH, 1) }
        val offset = (month.get(java.util.Calendar.DAY_OF_WEEK) - 2 + 7) % 7
        val length = month.getActualMaximum(java.util.Calendar.DAY_OF_MONTH)
        val prefix = dayFormat.format(month.time).take(8)
        val top = (1..length).maxOf { all.optJSONObject(prefix + "%02d".format(it))?.optLong("ms") ?: 0L }.coerceAtLeast(1L)
        val gap = (2.5f * resources.displayMetrics.density).toInt()
        fun weekRow(vararg cells: View) = LinearLayout(this).apply {
            cells.forEach { addView(it, LinearLayout.LayoutParams(0, if (it is TextView && it.tag == "day") dp(38) else -2, 1f).apply { setMargins(gap, gap, gap, gap) }) }
        }
        fun shade(v: Long) = (green and 0xFFFFFF) or ((0x40 + 0xBF * v / top).toInt() shl 24)
        val grid = column()
        grid.addView(weekRow(*"MTWTFSS".map { label(it.toString(), 11f, muted).apply { gravity = Gravity.CENTER } }.toTypedArray()))
        var day = 1 - offset
        while (day <= length) {
            grid.addView(weekRow(*(0 until 7).map {
                val n = day++
                val v = if (n in 1..length) all.optJSONObject(prefix + "%02d".format(n))?.optLong("ms") ?: 0L else -1L
                label(if (v >= 0) n.toString() else "", 11f, if (v * 100 / top > 60) page else muted).apply {
                    tag = "day"
                    gravity = Gravity.BOTTOM or Gravity.END; setPadding(0, 0, dp(5), dp(3))
                    if (v >= 0) background = round(if (v == 0L) edge else shade(v), 8)
                        .apply { if (prefix + "%02d".format(n) == todayKey) setStroke(dp(2), ink) }
                }
            }.toTypedArray()))
        }
        val legend = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END; setPadding(0, dp(12), 0, 0)
            addView(label("Less", 11f, muted))
            for (v in listOf(0L, top * 30 / 100, top * 55 / 100, top * 80 / 100, top)) addView(View(context).apply {
                background = round(if (v == 0L) edge else shade(v), 4)
            }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(6) })
            addView(label("More", 11f, muted).apply { setPadding(dp(6), 0, 0, 0) })
        }
        body.addView(panel(
            row(label(java.text.SimpleDateFormat("MMMM", java.util.Locale.ENGLISH).format(month.time), 14f, ink).apply { typeface = Typeface.DEFAULT_BOLD },
                label("minutes per day", 12f, muted).apply { gravity = Gravity.END }),
            grid.apply { setPadding(0, dp(10), 0, 0) }, legend))
        body.addView(label("Counted while audio plays. A lesson counts when you reach its end. A streak is consecutive days you reach your daily goal (set it in Settings).", 12f, muted).apply { setPadding(0, dp(12), 0, 0) })
    }

    private fun vocabulary(body: LinearLayout) {
        val pool = reviewPool()
        if (pool.isNotEmpty()) card(body, R.drawable.ic_cap, "Flashcards",
            "${minOf(10, pool.size)} of ${pool.size} words · " + (when (levels.size) { 0 -> "levels 1–4"; 1 -> "level ${levels.first()}"; else -> "levels " + levels.sorted().joinToString(", ") }), "Start") { startReview() }
        body.addView(row(*(0..5).map { n ->
            val on = if (n == 0) levels.isEmpty() else n in levels
            label(if (n == 0) "All" else "$n", 14f, if (on) green else muted).apply {
                gravity = Gravity.CENTER; setPadding(0, 24, 0, 24)
                if (on) background = round(soft)
                // a level is switched on or off on its own, so several can be studied together; All clears them
                setOnClickListener { levels = if (n == 0) emptySet() else if (n in levels) levels - n else levels + n; browse() }
            }
        }.toTypedArray()))
        val words = saved.keys().asSequence().toList().sorted()
            .filter { levels.isEmpty() || saved.getJSONObject(it).optInt("level", 1) in levels }
        if (words.isEmpty()) body.addView(label("No saved words here yet.", 14f, muted))
        if (words.size > 200) body.addView(label("Showing 200 of ${words.size}. Pick fewer levels to narrow it.", 14f, muted))
        else body.addView(label("${words.size} words", 14f, muted))
        for (w in words.take(200)) {
            val o = saved.getJSONObject(w)
            card(body, R.drawable.ic_vocab, w, levelText(o), "") { wordDialog(w, o.getString("def")) }
        }
    }

    // ---- flashcards: a short round over the words behind the level filters above
    private var deck = mutableListOf<String>()                  // words still to get right in this round
    private var missed = mutableSetOf<String>()                 // words answered "Again" at least once this round
    private var cardsTotal = 0
    private var promoted = 0
    private var reviewing = false
    private var revealed = false

    // All = the words being learned (levels 1-4); picked levels review exactly those
    private fun reviewPool() = saved.keys().asSequence().filter {
        val n = saved.getJSONObject(it).optInt("level", 1)
        if (levels.isEmpty()) n in 1..4 else n in levels
    }.toList()

    private fun startReview() {
        val pool = reviewPool()
        if (pool.isEmpty()) { toast("No words to review here yet."); return }
        // lower levels come up more often, with some luck so no two rounds are the same
        deck = pool.sortedBy { saved.getJSONObject(it).optInt("level", 1) + Math.random() * 3 }.take(10).toMutableList()
        missed = mutableSetOf(); cardsTotal = deck.size; promoted = 0
        reviewing = true; revealed = false
        showCard()
    }

    private fun leaveReview() { reviewing = false; deck.clear(); browse() }

    // the flashcards have their own dark "dictionary" look, whatever the app theme
    private val dictPage = Color.parseColor("#101113")
    private val dictCard = Color.parseColor("#1B1D20")
    private val dictInk = Color.parseColor("#ECEBE6")
    private val dictMuted = Color.parseColor("#9A9B9F")

    private fun serif(t: String, size: Float, color: Int, bold: Boolean = false) = label(t, size, color).apply {
        typeface = rAsset(if (bold) "Literata-Bold" else "Literata-Regular", Typeface.SERIF, bold); gravity = Gravity.CENTER
    }

    private fun pill(text: String, filled: Boolean, action: () -> Unit) = serif(text, 17f, if (filled) dictPage else dictInk, true).apply {
        setPadding(0, dp(15), 0, dp(15))
        background = round(if (filled) dictInk else dictPage, 28).apply { if (!filled) setStroke(dp(1), Color.parseColor("#4A4E55")) }
        setOnClickListener { action() }
    }

    private fun paintCards(root: View) {
        paint(root)
        root.setBackgroundColor(dictPage)
        window.statusBarColor = dictPage
        window.navigationBarColor = dictPage
    }

    private fun ipa(w: String): String = db.rawQuery(
        "SELECT ipa FROM word WHERE word = ? COLLATE NOCASE AND ipa <> '' LIMIT 1", arrayOf(w))
        .use { if (it.moveToFirst()) "/" + it.getString(0).trim('/') + "/" else "" }

    private fun showCard() {
        val w = deck.firstOrNull() ?: return reviewDone()
        val o = saved.getJSONObject(w)
        val root = column().apply { setPadding(dp(16), dp(14), dp(16), dp(16)) }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.END }
        head.addView(serif("${cardsTotal - deck.size} / $cardsTotal", 15f, dictMuted))
        head.addView(serif("✕", 22f, dictMuted).apply { setPadding(dp(16), dp(8), dp(4), dp(8)); setOnClickListener { leaveReview() } })
        root.addView(head)

        val flip = View.OnClickListener { revealed = !revealed; showCard() }
        val text = column().apply { gravity = Gravity.CENTER; setPadding(dp(24), dp(24), dp(24), dp(24)); setOnClickListener(flip) }
        fun add(v: View, top: Int = 0) = text.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
        if (!revealed) {
            // long words get smaller type so they stay on one line
            val size = ((resources.configuration.screenWidthDp - 80) / (w.length * 0.62f)).coerceIn(30f, 76f)
            add(serif(w, size, dictInk, true).apply { setTextSize(TypedValue.COMPLEX_UNIT_DIP, size) })
            val sound = ipa(w)
            if (sound.isNotEmpty()) add(serif(sound, 20f, dictMuted), 10)
        } else {
            // Portuguese large, then the saved meaning or the dictionary definitions
            val pt = portuguese(w)
            val meaning = o.optString("def").ifBlank { definitions(w) }.trim()
            if (pt.isNotBlank()) add(serif(pt, 34f, dictInk, true))
            if (meaning.isNotEmpty()) add(serif(meaning, 18f, dictMuted), 14)
            if (pt.isBlank() && meaning.isEmpty()) add(serif("No definition saved for this word.", 18f, dictMuted))
        }
        val face = ScrollView(this).apply {
            isFillViewport = true
            background = round(dictCard, 6).apply { setStroke(dp(1), Color.parseColor("#2E3136")) }
            addView(text)
        }
        root.addView(face, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(10); bottomMargin = dp(14) })
        root.addView(LinearLayout(this).apply {
            addView(pill("Again", false) { grade(false) }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(5) })
            addView(pill("Good", true) { grade(true) }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(5) })
        })
        paintCards(root)
        setContentView(root)
    }

    // Good moves the word up one level (only if it was right the first time this round); Again brings it back later
    private fun grade(good: Boolean) {
        val w = deck.firstOrNull() ?: return
        deck.removeAt(0)
        if (good) {
            val o = saved.getJSONObject(w)
            val level = o.optInt("level", 1)
            if (w !in missed && level in 1..4) {
                put("words", w, JSONObject().put("def", o.optString("def")).put("level", level + 1)
                    .put("lesson", o.optString("lesson")).put("at", System.currentTimeMillis()))
                saved = merged()
                promoted++
            }
        } else { missed.add(w); deck.add(w) }
        revealed = false
        showCard()
    }

    private fun reviewDone() {
        val moved = when (promoted) { 0 -> "none moved up a level"; 1 -> "1 moved up a level"; else -> "$promoted moved up a level" }
        val root = column().apply { gravity = Gravity.CENTER; setPadding(dp(24), dp(24), dp(24), dp(24)) }
        root.addView(serif("Round complete", 40f, dictInk, true))
        root.addView(serif("$cardsTotal words · $moved", 16f, dictMuted).apply { setPadding(0, dp(10), 0, dp(28)) })
        root.addView(pill("Another round", true) { startReview() })
        root.addView(pill("Back to vocabulary", false) { leaveReview() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        paintCards(root)
        setContentView(root)
    }

    private fun uri(d: Doc, root: Uri = tree!!) = DC.buildDocumentUriUsingTree(root, d.id)

    // the text file that goes with a lesson's audio (srt/vtt first, then txt, then json)
    private fun pickText(audio: Doc, texts: List<Doc>, root: Uri = tree!!): Doc? {
        val want = plain(audio.name.dropLast(4))
        val order = listOf("srt", "vtt", "txt", "json")
        return texts.filter { plain(it.name.substringBeforeLast('.')).startsWith(want) && it.name.substringAfterLast('.').lowercase() in order }
            .minWithOrNull(compareBy({ plain(it.name.substringBeforeLast('.')) != want }, { order.indexOf(it.name.substringAfterLast('.').lowercase()) }, { it.name.length }))
            ?: texts.firstOrNull { it.name.endsWith(".json", true) && plain(info(it, root).audio) == plain(audio.name) }
    }

    // what a JSON file says about itself: the audio it asks for (file name only, or ""), and its title if it is a book.
    // Each file is read once.
    private class Info(val audio: String, val book: String?)
    private val infos = java.util.concurrent.ConcurrentHashMap<String, Info>()
    private fun info(text: Doc, root: Uri): Info {
        val ck = "$root|${text.id}"
        infos[ck]?.let { return it }
        return try {
            val raw = contentResolver.openInputStream(uri(text, root))!!.bufferedReader().use { it.readText() }.removePrefix("\uFEFF")
            val audio = try { JSONObject(raw).optString("audio").substringAfterLast('/') } catch (e: org.json.JSONException) { "" }
            Info(audio, parseBook(raw)?.let { it.title.ifEmpty { stemOf(text.name) } }).also { infos[ck] = it }
        } catch (e: Exception) { Info("", null) }               // unreadable for now: try again next time
    }
    private fun isPlain(text: Doc?) = text?.name?.substringAfterLast('.')?.lowercase() in listOf("json", "txt")

    // viaQueue: opened by Play all, so the queue stays and the audio starts from its beginning.
    // Any other lesson ends the queue. Returns false when the audio can't be opened.
    private fun lesson(audio: Doc, folder: List<Pair<String, String>>, adopt: Boolean = false, viaQueue: Boolean = false): Boolean {
        if (!adopt) {
            close(false)                                        // keep the playback service alive between lessons
            if (!viaQueue) Playback.queue = null
        }
        val ready = pre?.takeIf { it.audioId == audio.id && it.folderId == folder.last().first }
        pre = null
        val (episodes, texts) = ready?.layout ?: layout(folder.last().first)
        val stem = audio.name.dropLast(4)
        val text = pickText(audio, texts)
        plainText = isPlain(text)
        if (text == null) toast("No text file found for “$stem” (checked ${texts.size} files)")
        var found: Book? = null
        try {
            lines = text?.let { d ->
                val raw = ready?.raw?.takeIf { ready?.textName == d.name } ?: contentResolver.openInputStream(uri(d))!!.bufferedReader().use { it.readText() }
                if (d.name.endsWith(".json", true)) {
                    found = parseBook(raw)
                    if (found != null) emptyList() else parseJson(raw).also { if (it.isEmpty()) toast("No text found in “${d.name}”") }
                } else parse(raw)
            } ?: emptyList()
            key = path(folder, audio.name)
            val p = if (adopt) Playback.player!! else (ready?.player?.takeIf { !viaQueue })
                ?: newPlayer(audio, tree!!, if (viaQueue) 0 else prefs.obj("pos").optJSONObject(key)?.optInt("ms") ?: 0)
            p.setOnCompletionListener {
                showPlay(false)
                if (Playback.queue != null) { queueEnded(); return@setOnCompletionListener }
                markDone()
                Playback.ended()
                val next = episodes.getOrNull(episodes.indexOfFirst { it.id == audio.id } + 1)
                if (fromPlaylist && next != null) { Playback.stayAwake(this); handler.post { lesson(next, folder); toggle() } }
            }
            player = p
            Playback.title = stem
            baseSubtitle = key.substringBeforeLast('/', "").substringAfterLast('/').ifEmpty { "COMPANION" }
            Playback.subtitle = baseSubtitle + queueSuffix()
            Playback.stepLine = { d -> step(d) }
            Playback.service?.update()
        } catch (e: Exception) { close(!viaQueue); toast("Can't open this lesson: ${e.message}"); return false }
        book = found
        val offset = found?.let { resumeBook(it) } ?: -1
        put("last", "item", entry(audio, folder))
        remember(audio, folder)
        current = -1
        found?.let { b ->
            readerText(b.chapters[b.at].title, b.title.ifEmpty { stem })
            readerScreen(b.title.ifEmpty { stem }, anchor = offset)
            handler.post(tick); return true
        }
        if (theme == 3) { readerText(stem, baseSubtitle); readerScreen(stem); handler.post(tick); return true }
        val root = column()
        root.addView(row(TextView(this).apply { this.text = stem; textSize = 16f; setTextColor(ink); setPadding(32, 24, 32, 8) }))
        queueLabel = null
        if (Playback.queue != null) {
            val info = label("", 12f, muted).apply { setPadding(32, 0, 32, 8) }
            queueLabel = info
            root.addView(info)
            showQueueInfo()
        }
        list = ListView(this).apply {
            adapter = transcript
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(v: AbsListView, state: Int) { if (state == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) clearSelection() }
                override fun onScroll(v: AbsListView, first: Int, visible: Int, total: Int) {}
            })
        }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        if (karaoke || theme == 0) addSeekBar(root)             // Signature and Midnight show the progress bar
        root.addView(controls())
        paint(root)
        setContentView(root)
        handler.post(tick)
        return true
    }

    private fun showPlay(on: Boolean) {
        playIcon?.let { if (it.tag != on) { it.tag = on; it.setImageResource(if (on) R.drawable.ic_pause else R.drawable.ic_play) } }
    }

    // one control style for every theme: icons with an underline bar
    private fun cell(content: View, on: Boolean, accent: Int = green, height: Int = 52, action: (View, View) -> Unit): LinearLayout {
        val bar = View(this).apply { setBackgroundColor(if (on) accent else Color.TRANSPARENT) }
        return column().apply {
            addView(content, LinearLayout.LayoutParams(-1, dp(height)))
            addView(bar, LinearLayout.LayoutParams(-1, dp(3)))
            setOnClickListener { action(content, bar) }
        }
    }

    private fun glyph(res: Int, size: Int, color: Int, over: String? = null) = FrameLayout(this).apply {
        val img = icon(res, color)
        addView(img, FrameLayout.LayoutParams(dp(size), dp(size), Gravity.CENTER))
        if (over != null) addView(label(over, 8f, color).apply { typeface = Typeface.DEFAULT_BOLD }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        tag = img
    }

    // speed, -10, play (centered), +10, repeat the current line
    private fun controls(accent: Int = green, dim: Int = muted, reader: Boolean = false): LinearLayout {
        val h = if (reader) 50 else 52
        val play = glyph(R.drawable.ic_play, 34, accent)
        playIcon = play.tag as ImageView
        val speedText = label("${speed}x", if (reader) 13f else 14f, dim).apply { typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER }
        val noRepeat = plainText                                 // JSON/TXT have no line timing, so there is nothing to repeat
        val again = glyph(R.drawable.ic_repeat, 24, if (repeat && !noRepeat) accent else dim)
        return row(
            cell(speedText, false, accent, h) { _, _ ->
                speed = when (speed) { 1f -> 1.25f; 1.25f -> 0.75f; else -> 1f }
                speedText.text = "${speed}x"
                if (player!!.isPlaying) applySpeed()
            },
            cell(glyph(R.drawable.ic_back10, 26, dim, "10"), false, accent, h) { _, _ -> seek(player!!.currentPosition - 10000) },
            cell(play, !reader, accent, h) { _, _ -> toggle() },
            cell(glyph(R.drawable.ic_fwd10, 26, dim, "10"), false, accent, h) { _, _ -> seek(player!!.currentPosition + 10000) },
            cell(again, repeat && !noRepeat, accent, h) { _, bar ->
                repeat = !repeat
                (again.tag as ImageView).setColorFilter(if (repeat) accent else dim)
                bar.setBackgroundColor(if (repeat) accent else Color.TRANSPARENT)
            }.apply { if (noRepeat) { alpha = 0.3f; isEnabled = false; setOnClickListener(null); isClickable = false } }
        ).apply { if (!reader) setPadding(dp(8), 0, dp(8), dp(8)) }
    }

    // tap on empty space in a line: left third = previous line, right third = next, middle = play this line again
    private fun blank(n: Int, fraction: Float) {
        if (fraction < 1f / 3) step(-1)
        else if (fraction > 2f / 3) step(1)
        else lines.getOrNull(n)?.let {
            if (it.start >= 0) { seek(it.start); if (player?.isPlaying == false) toggle() }
        }
    }

    private fun applySpeed() { Playback.applySpeed(); Playback.service?.sync() }
    private fun toggle() {
        val p = player ?: return
        if (p.isPlaying) { Playback.pause(); savePosition() }
        else { clearSelection(); if (shown) askNotifications(); Playback.play(this) }
        showPlay(Playback.playing)
        window.decorView.keepScreenOn = Playback.playing
    }

    // Android 13+ asks once; without it the lock-screen controls may not show
    private fun askNotifications() {
        if (Build.VERSION.SDK_INT < 33 || prefs.getBoolean("askedNotifications", false)) return
        prefs.edit().putBoolean("askedNotifications", true).apply()
        if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 5)
    }

    private fun seek(ms: Int, sync: Boolean = true) {
        clearSelection(); current = -1
        if (sync) Playback.seek(ms) else player?.seekTo(ms.coerceAtLeast(0))
    }

    private fun follow() {
        val p = player ?: return
        val now = p.currentPosition
        val tick = SystemClock.elapsedRealtime()
        if (p.isPlaying && lastTick > 0) pending += minOf(tick - lastTick, 1000L)
        lastTick = if (p.isPlaying) tick else 0
        if (pending > 15000) flushStats()
        if (p.isPlaying && tick - lastSave > 5000) { lastSave = tick; savePosition() }   // resume point survives a kill in the background
        lines.getOrNull(current)?.let { if (repeat && p.isPlaying && it.start >= 0 && now >= it.end) { p.seekTo(it.start); Playback.service?.sync(); return } }
        if (shown) {
            showPlay(p.isPlaying)                                // the lock screen or headphones may have changed it
            window.decorView.keepScreenOn = p.isPlaying
            if (p.isPlaying && selLine >= 0) clearSelection()
            seekBar?.let { if (!it.isPressed) it.progress = now }
        }
        val i = lines.indexOfLast { it.start in 0..now }
        if (i != current) {
            current = i
            if (shown) {
                if (reader != null) readerCurrent(i)
                else {
                    transcript.notifyDataSetChanged()
                    if (i >= 0 && !focused()) list?.smoothScrollToPositionFromTop(i, if (karaoke) list!!.height / 3 else 200)
                }
            }
        }
    }

    // JSON transcripts: only the text is read, one line per paragraph, with no timing (like a .txt file).
    //   {"passages":[{"text":"…\n\n…"}]}      each passage's "text"; blank lines split paragraphs
    //   {"stories":[{"paragraphs":["…"]}]}     each paragraph string
    //   {"paragraphs":[{"en":"…","pt":null}]}  the "en" side of each paragraph
    //   {"lines":[{"en":"…","pt":"…"}]}        unit lessons: the "en" side of each line, in order
    // Stray scanner tokens such as "wYzN3IjN4kjM" are dropped, and paragraphs left empty are skipped.
    private fun parseJson(raw: String): List<Line> {
        val out = mutableListOf<String>()
        val junk = Regex("\\b(?=[A-Za-z0-9]*\\d)(?=[A-Za-z0-9]*[a-z])(?=[A-Za-z0-9]*[A-Z])[A-Za-z0-9]{10,}\\b")
        fun add(t: String) = t.replace(junk, " ").split(Regex("\\n\\s*\\n"))
            .map { it.replace(Regex("\\s+"), " ").trim() }.filter { it.isNotEmpty() }.forEach { out.add(it) }
        fun walk(v: Any?) {
            when (v) {
                is String -> add(v)
                is JSONArray -> for (i in 0 until v.length()) walk(v.opt(i))
                is JSONObject -> for (k in listOf("passages", "stories", "paragraphs", "lines", "text", "en")) if (v.has(k)) { walk(v.opt(k)); break }
            }
        }
        try { walk(org.json.JSONTokener(raw.removePrefix("\uFEFF")).nextValue()) } catch (e: Exception) { toast("Can't read this JSON file.") }
        return out.map { Line(-1, Int.MAX_VALUE, it) }
    }

    private fun parse(raw: String): List<Line> {
        val src = raw.removePrefix("\uFEFF").lines()
        val time = "(?:(\\d+):)?(\\d{1,2}):(\\d{2})[,.](\\d{1,3})"
        val cue = Regex("$time\\s*-->\\s*$time")
        val out = mutableListOf<Line>()
        src.forEachIndexed { n, s ->
            val m = cue.find(s) ?: return@forEachIndexed
            fun at(o: Int): Int {
                val (h, mi, se, ms) = m.groupValues.subList(o, o + 4)
                return ((h.toIntOrNull() ?: 0) * 3600 + mi.toInt() * 60 + se.toInt()) * 1000 + ms.padEnd(3, '0').toInt()
            }
            val body = src.drop(n + 1).takeWhile { it.isNotBlank() }.joinToString(" ").replace(Regex("<[^>]+>"), "")
            out.add(Line(at(1), at(5), body))
        }
        if (out.isNotEmpty()) return out
        val stamp = Regex("^\\[(\\d+):(\\d{2})]\\s*(.*)")
        val txt = src.filter { it.isNotBlank() }.map { s ->
            stamp.find(s)?.destructured?.let { (m, sec, t) -> Line((m.toInt() * 60 + sec.toInt()) * 1000, 0, t) } ?: Line(-1, 0, s)
        }
        return txt.mapIndexed { i, l -> Line(l.start, txt.getOrNull(i + 1)?.start?.takeIf { it >= 0 } ?: Int.MAX_VALUE, l.text) }
    }

    private fun spans(s: SpannableStringBuilder, l: Line) {
        fun link(from: Int, to: Int, color: Int?, action: () -> Unit) = s.setSpan(object : ClickableSpan() {
            override fun onClick(v: View) = action()
            override fun updateDrawState(p: TextPaint) { color?.let { p.color = it } }
        }, from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val base = s.length
        s.append(l.text)
        var index = 0
        Regex("\\p{L}+(['’]\\p{L}+)*").findAll(l.text).forEach { m ->
            val line = lines.indexOf(l)
            val k = index++
            s.setSpan(object : ClickableSpan() {
                override fun onClick(v: View) = select(v as TextView, line, k, base + m.range.last)
                override fun updateDrawState(p: TextPaint) { if (line == selLine && k in selFrom..selTo) p.color = Color.WHITE }
            }, base + m.range.first, base + m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val level = forms(m.value.lowercase().replace('’', '\'')).firstNotNullOfOrNull { saved.optJSONObject(it) }?.optInt("level", 1)
            val color = if (level == null) (blue and 0xFFFFFF) or 0x55000000 else if (level in 1..4) fade(level) else null
            if (color != null) s.setSpan(BackgroundColorSpan(color),
                base + m.range.first, base + m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        underline(s, base, l.text)
        if (lines.indexOf(l) == selLine) {
            val t = wordRegex.findAll(l.text).toList()
            s.setSpan(BackgroundColorSpan(Color.parseColor("#1976D2")), base + t[selFrom].range.first,
                base + t[selTo].range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun refresh() { transcript.notifyDataSetChanged(); readerSync() }

    private fun step(d: Int): Boolean {
        var i = current + d
        while (i in lines.indices && lines[i].start < 0) i += d
        val l = lines.getOrNull(i) ?: return false
        if (l.start < 0) return false
        seek(l.start)
        return true
    }

    private fun onWord(tv: TextView, x: Float, y: Float): Boolean {
        val layout = tv.layout ?: return false
        val top = y - tv.totalPaddingTop
        if (top < 0 || top > layout.height) return false
        val line = layout.getLineForVertical(top.toInt())
        val left = x - tv.totalPaddingLeft
        if (left < layout.getLineLeft(line) || left > layout.getLineRight(line)) return false
        val at = layout.getOffsetForHorizontal(line, left)
        return (tv.text as Spanned).getSpans(at, at, ClickableSpan::class.java).isNotEmpty()
    }

    private fun addSeekBar(root: LinearLayout, accent: Int = green, track: Int? = null) {
        seekBar = SeekBar(this).apply {
            max = player!!.duration; progress = player!!.currentPosition
            progressTintList = ColorStateList.valueOf(accent); thumbTintList = ColorStateList.valueOf(accent)
            track?.let { progressBackgroundTintList = ColorStateList.valueOf(it) }
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar, v: Int, user: Boolean) { if (user) seek(v, false) }
                override fun onStartTrackingTouch(b: SeekBar) {}
                override fun onStopTrackingTouch(b: SeekBar) { Playback.service?.sync() }
            })
        }
        root.addView(seekBar)
    }

    private val transcript = object : BaseAdapter() {
        override fun getCount() = if (focused()) 1 else lines.size
        override fun getItem(i: Int) = lines[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val n = if (focused()) current.coerceAtLeast(0) else i
            val l = lines[n]
            val s = SpannableStringBuilder()
            spans(s, l)
            var x = 0f
            var y = 0f
            return (old as? TextView ?: TermText(this@MainActivity).apply {
                movementMethod = LinkMovementMethod.getInstance()
            }).apply {
                text = s
                val on = n == current
                textSize = prefs.getInt("size", 24).toFloat() + if (focused()) 10 else if (karaoke && on) 8 else 0
                gravity = if (focused()) Gravity.CENTER else if (karaoke) Gravity.CENTER_HORIZONTAL else Gravity.START
                minHeight = if (focused()) parent.height else 0
                setPadding(32, 16, 32, 16)
                setTypeface(fonts[fontIndex()].second, if (karaoke && on) Typeface.BOLD else Typeface.NORMAL)
                setLineSpacing(0f, lineSpacing())
                setBackgroundColor(if (on && !focused() && !karaoke) soft else Color.TRANSPARENT)
                setTextColor(if (karaoke && on) green else ink)
                alpha = if (karaoke && !on) 0.35f else 1f
                // blank space: left half goes to the previous line, right half to the next
                setOnTouchListener { _, e -> x = e.x; y = e.y; false }
                setOnClickListener { if (!onWord(this, x, y)) { if (selLine >= 0) closeTip() else blank(n, x / width) } }
                setOnLongClickListener { if (l.start >= 0) seek(l.start); true }
            }
        }
    }

    private val irregular by lazy {
        "be:was were been being am is are|have:has had|do:does did done|go:goes went gone|get:got gotten|make:made|come:came|see:saw seen|say:said|take:took taken|know:knew known|think:thought|find:found|give:gave given|tell:told|become:became|leave:left|feel:felt|bring:brought|begin:began begun|keep:kept|hold:held|write:wrote written|stand:stood|hear:heard|mean:meant|meet:met|run:ran|pay:paid|sit:sat|speak:spoke spoken|lead:led|grow:grew grown|lose:lost|fall:fell fallen|send:sent|build:built|understand:understood|draw:drew drawn|break:broke broken|spend:spent|drive:drove driven|buy:bought|wear:wore worn|choose:chose chosen|eat:ate eaten|sleep:slept|throw:threw thrown|catch:caught|teach:taught|sell:sold|fight:fought|fly:flew flown|forget:forgot forgotten|hide:hid hidden|drink:drank drunk|sing:sang sung|swim:swam swum|wake:woke woken|steal:stole stolen|child:children|man:men|woman:women|person:people|foot:feet|tooth:teeth|mouse:mice|good:better best|bad:worse worst".split("|").flatMap { e -> e.substringAfter(':').split(' ').map { it to e.substringBefore(':') } }.toMap()
    }

    // Exact word first, then irregular forms, contractions and common endings.
    private fun forms(w: String): List<String> {
        val out = mutableListOf(w)
        irregular[w]?.let { out.add(it) }
        for (end in listOf("n't", "'ll", "'ve", "'re", "'m", "'d", "'s")) if (w.endsWith(end)) {
            val b = w.removeSuffix(end)
            out.add(b)
            irregular[b]?.let { out.add(it) }
        }
        if (w.endsWith("ies") || w.endsWith("ied")) out.add(w.dropLast(3) + "y")
        for (end in listOf("s", "es", "d", "ed", "ing")) if (w.endsWith(end) && w.length > end.length + 1) {
            val b = w.dropLast(end.length)
            out.add(b)
            if (end == "ed" || end == "ing") {
                out.add(b + "e")
                if (b.length > 2 && b.last() == b[b.length - 2]) out.add(b.dropLast(1))
            }
        }
        return out
    }

    // =====================================================================
    // Reader theme (the fourth theme): book pages, Paper / Sepia / Dusk / Night colours,
    // tap zones, an "Aa" sheet for the text, and a sheet for looking words up.
    // =====================================================================
    private val rThemes = listOf(
        RTheme("paper", "Paper", 0xFFFBF8F1.toInt(), 0xFF26231E.toInt(), 0xFF8B8576.toInt(), 0x260F8F63, 0xFF0F8F63.toInt(), 0xFFFFFFFF.toInt(), 0xFFE7E1D3.toInt(), 0xFFC400),
        RTheme("sepia", "Sepia", 0xFFF1E4C8.toInt(), 0xFF41331F.toInt(), 0xFF8D7A5C.toInt(), 0x332F7D5B, 0xFF2D7A58.toInt(), 0xFFF8EED8.toInt(), 0xFFDCCAA3.toInt(), 0xFFAA00),
        RTheme("dusk", "Dusk", 0xFF2A2E33.toInt(), 0xFFD6D6CF.toInt(), 0xFF8F9599.toInt(), 0x2934D399, 0xFF34D399.toInt(), 0xFF353A40.toInt(), 0xFF434A51.toInt(), 0xFFD51F),
        RTheme("night", "Night", 0xFF111416.toInt(), 0xFFD9DEE0.toInt(), 0xFF7F8A91.toInt(), 0x2B34D399, 0xFF34D399.toInt(), 0xFF171B1D.toInt(), 0xFF2A3033.toInt(), 0xFFD51F)
    )
    private fun rTheme() = rThemes.firstOrNull { it.key == prefs.getString("rTheme", "sepia") } ?: rThemes[1]
    private fun rDark(t: RTheme) = t.key == "dusk" || t.key == "night"
    private fun sp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v.toFloat(), resources.displayMetrics)

    private val faceCache = HashMap<String, Typeface>()
    private fun rAsset(name: String, fallback: Typeface, bold: Boolean) = faceCache.getOrPut(name) {
        try { Typeface.createFromAsset(assets, "fonts/$name.ttf") } catch (e: Exception) { Typeface.create(fallback, if (bold) Typeface.BOLD else Typeface.NORMAL) }
    }
    private fun rFace(bold: Boolean): Typeface = when (prefs.getInt("rFont", 0)) {
        1 -> rAsset(if (bold) "AtkinsonHyperlegible-Bold" else "AtkinsonHyperlegible-Regular", Typeface.SANS_SERIF, bold)
        2 -> Typeface.create(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)
        else -> rAsset(if (bold) "Literata-Bold" else "Literata-Regular", Typeface.SERIF, bold)
    }

    private var reader: ReaderView? = null
    private var rStem = ""
    private var rText = ""
    private var rParas = listOf<Para>()
    private var lStart = IntArray(0)                            // where each transcript line starts in the page text (-1: not shown)
    private var lEnd = IntArray(0)
    private var wStart = IntArray(0)                            // every word: where it is, which line, which word of the line
    private var wEnd = IntArray(0)
    private var wLine = IntArray(0)
    private var wK = IntArray(0)
    private var rMarksFor: JSONObject? = null
    private var rScrim: View? = null
    private var rSettings: View? = null
    private var rLookup: View? = null
    private var rLookupBox: LinearLayout? = null
    private var rTipCard: LinearLayout? = null                  // the compact lookup, a card by the tapped word
    private var rStage: View? = null
    private var rChrome = listOf<View>()
    private var rPlayer: View? = null
    private var rBare = false
    private var rHintView: TextView? = null
    private var rFirstReveal = true
    private var rPg: TextView? = null
    private var rPc: TextView? = null
    private val rApplyTask = Runnable { rApply() }

    private fun readerDetach() {
        reader = null; rScrim = null; rSettings = null; rLookup = null; rLookupBox = null; rTipCard = null; rStage = null
        rChrome = emptyList(); rPlayer = null; rHintView = null; rPg = null; rPc = null
        handler.removeCallbacks(rApplyTask)
    }

    private fun lightBars(on: Boolean) {
        if (Build.VERSION.SDK_INT < 23) return
        var f = window.decorView.systemUiVisibility
        f = if (on) f or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else f and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        if (Build.VERSION.SDK_INT >= 26) f = if (on) f or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else f and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
        window.decorView.systemUiVisibility = f
    }

    // the transcript as book text: a title, a byline, then paragraphs. Timed lines are joined into a paragraph
    // until a sentence ends after a pause of 0.8 s or more (or the paragraph gets long); JSON/TXT lines are paragraphs.
    private fun readerText(title: String, sub: String) {
        val sb = StringBuilder()
        val paras = ArrayList<Para>()
        fun para(kind: Int, s: String) { if (sb.isNotEmpty()) sb.append('\n'); val a = sb.length; sb.append(s); paras.add(Para(a, sb.length, kind)) }
        para(0, title.replace('\n', ' '))
        para(1, sub.uppercase().replace('\n', ' '))
        lStart = IntArray(lines.size) { -1 }
        lEnd = IntArray(lines.size) { -1 }
        val ends = Regex("[.!?…][\"”’')\\]]*\\s*$")
        val groups = ArrayList<List<Int>>()
        var group = ArrayList<Int>()
        var len = 0
        var prev = -1
        lines.forEachIndexed { i, l ->
            if (l.text.isBlank()) return@forEachIndexed
            if (prev >= 0) {
                val p = lines[prev]
                val gap = if (p.start >= 0 && l.start >= 0 && p.end != Int.MAX_VALUE) l.start - p.end else 0
                if (l.start < 0 || (ends.containsMatchIn(p.text) && (gap >= 800 || len > 600))) { groups.add(group); group = ArrayList(); len = 0 }
            }
            group.add(i); len += l.text.length; prev = i
        }
        if (group.isNotEmpty()) groups.add(group)
        groups.forEachIndexed { gi, g ->
            if (sb.isNotEmpty()) sb.append('\n')
            val a = sb.length
            g.forEachIndexed { k, idx ->
                if (k > 0) sb.append(' ')
                lStart[idx] = sb.length
                sb.append(lines[idx].text.replace('\n', ' '))
                lEnd[idx] = sb.length
            }
            paras.add(Para(a, sb.length, if (gi == 0 || book?.let { it.chapters[it.at].list } == true) 2 else 3))
        }
        rText = sb.toString(); rParas = paras
        val ws = ArrayList<Int>(); val we = ArrayList<Int>(); val wl = ArrayList<Int>(); val wk = ArrayList<Int>()
        lines.forEachIndexed { i, l ->
            if (lStart[i] < 0) return@forEachIndexed
            var k = 0
            for (m in wordRegex.findAll(l.text.replace('\n', ' '))) { ws.add(lStart[i] + m.range.first); we.add(lStart[i] + m.range.last + 1); wl.add(i); wk.add(k++) }
        }
        wStart = ws.toIntArray(); wEnd = we.toIntArray(); wLine = wl.toIntArray(); wK = wk.toIntArray()
    }

    // yellow fill = saved (stronger when newer), blue dots = new word, underline = phrase
    private fun readerMarks(): List<Mark> {
        val t = rTheme()
        val dot = 0xFF4DA6E8.toInt()
        val alpha = intArrayOf(0x99, 0x73, 0x52, 0x33)
        val out = ArrayList<Mark>()
        if (book?.let { it.chapters[it.at].list } == true) return out    // no "new word" dots all over a glossary
        for (i in lines.indices) {
            if (lStart[i] < 0) continue
            val text = lines[i].text.replace('\n', ' ')
            for (m in wordRegex.findAll(text)) {
                val level = forms(m.value.lowercase().replace('’', '\'')).firstNotNullOfOrNull { saved.optJSONObject(it) }?.optInt("level", 1)
                val a = lStart[i] + m.range.first
                val b = lStart[i] + m.range.last + 1
                if (level == null) out.add(Mark(a, b, 1, dot))
                else if (level in 1..4) out.add(Mark(a, b, 0, (alpha[level - 1] shl 24) or t.y))
            }
            val tk = wordRegex.findAll(text).toList()
            for ((term, at) in matches(text)) {
                val level = (saved.optJSONObject(term.parts.joinToString(" ")) ?: saved.optJSONObject(term.lemma))?.optInt("level", 1)
                val color = if (level == null) dot else if (level in 1..4) (t.y or ((0xFF - (level - 1) * 0x33) shl 24)) else continue
                var from = 0
                for (k in at.indices) if (k == at.lastIndex || at[k + 1] != at[k] + 1) {
                    out.add(Mark(lStart[i] + tk[at[from]].range.first, lStart[i] + tk[at[k]].range.last + 1, 2, color))
                    from = k + 1
                }
            }
        }
        return out
    }

    // marks follow the saved words; the selection follows the taps
    private fun readerSync() {
        val r = reader ?: return
        if (rMarksFor !== saved) { rMarksFor = saved; r.setMarks(readerMarks()) }
        if (selLine in lines.indices && lStart[selLine] >= 0) {
            val t = wordRegex.findAll(lines[selLine].text.replace('\n', ' ')).toList()
            if (selFrom in t.indices && selTo in t.indices) { r.setSelection(lStart[selLine] + t[selFrom].range.first, lStart[selLine] + t[selTo].range.last + 1); return }
        }
        r.setSelection(-1, -1)
    }

    private fun readerCurrent(i: Int, reveal: Boolean = true) {
        val r = reader ?: return
        val a = lStart.getOrElse(i) { -1 }
        if (i < 0 || a < 0) { r.setActive(-1, -1); return }
        r.setActive(a, lEnd[i])
        if (reveal && prefs.getBoolean("rFollow", true)) { r.reveal(a, rFirstReveal); rFirstReveal = false }
    }

    private fun readerWord(off: Int): Boolean {
        var lo = 0
        var hi = wStart.size - 1
        var f = -1
        while (lo <= hi) { val m = (lo + hi) ushr 1; if (wStart[m] <= off) { f = m; lo = m + 1 } else hi = m - 1 }
        if (f < 0 || off >= wEnd[f]) return false
        select(null, wLine[f], wK[f], 0)
        return true
    }

    private fun readerHold(off: Int) {
        var n = -1
        for (i in lines.indices) { if (lStart[i] < 0) continue; if (lStart[i] <= off) n = i else break }
        val l = lines.getOrNull(n) ?: return
        if (l.start >= 0) { seek(l.start); rHint("Jumped to this sentence") }
    }

    private fun rHint(text: String) {
        val h = rHintView ?: return
        h.text = text
        h.animate().cancel()
        h.alpha = 1f
        h.animate().alpha(0f).setStartDelay(1400).setDuration(300).start()
    }

    private fun rToggleChrome() {
        rBare = !rBare
        if (selLine >= 0) clearSelection()
        rHideAll()
        rChrome.forEach { v ->
            v.animate().cancel()
            if (rBare) v.animate().alpha(0f).translationY(if (v === rPlayer) dp(12).toFloat() else -dp(12).toFloat()).setDuration(200)
                .withEndAction { v.visibility = View.INVISIBLE }.start()
            else { v.visibility = View.VISIBLE; v.animate().alpha(1f).translationY(0f).setDuration(200).start() }
        }
    }

    // ---- sheets
    private fun rShow(sheet: View?, modal: Boolean) {
        val scrim = rScrim ?: return
        sheet ?: return
        listOf(rSettings, rLookup).filter { it !== sheet }.forEach { hideSheet(it) }
        rTipCard?.visibility = View.GONE
        scrim.isClickable = modal
        scrim.animate().cancel()
        if (scrim.visibility != View.VISIBLE) { scrim.visibility = View.VISIBLE; scrim.alpha = 0f }
        scrim.animate().alpha(1f).setDuration(200).start()
        if (sheet.visibility == View.VISIBLE) return            // already up: the lookup is reused for the next word
        sheet.animate().cancel()
        sheet.visibility = View.VISIBLE
        sheet.alpha = 0f
        sheet.post {
            sheet.translationY = sheet.height * 1.05f
            sheet.alpha = 1f
            sheet.animate().translationY(0f).setDuration(260).setInterpolator(DecelerateInterpolator()).start()
        }
    }

    private fun hideSheet(s: View?) {
        s ?: return
        if (s.visibility != View.VISIBLE) return
        s.animate().cancel()
        s.animate().translationY(s.height * 1.05f).setDuration(220).withEndAction { s.visibility = View.GONE }.start()
    }

    private fun rScrimOff() {
        val sc = rScrim ?: return
        if (sc.visibility != View.VISIBLE) return
        sc.animate().cancel()
        sc.animate().alpha(0f).setDuration(200).withEndAction { sc.visibility = View.GONE }.start()
    }

    private fun rHideAll() { hideSheet(rSettings); hideSheet(rLookup); rTipCard?.visibility = View.GONE; rScrimOff() }
    private fun rCloseLookup() { hideSheet(rLookup); rTipCard?.visibility = View.GONE; if (rSettings?.visibility != View.VISIBLE) rScrimOff() }

    // the compact card goes below the selected word, or above it when there is no room
    private fun rPlaceTip() {
        val card = rTipCard ?: return
        val rv = reader ?: return
        val stage = rStage ?: return
        val root = card.parent as? View ?: return
        val span = rv.selectionSpan() ?: return
        val r0 = IntArray(2).also { root.getLocationInWindow(it) }
        val v0 = IntArray(2).also { rv.getLocationInWindow(it) }
        val s0 = IntArray(2).also { stage.getLocationInWindow(it) }
        val top = v0[1] - r0[1] + span[0]
        val bottom = v0[1] - r0[1] + span[1]
        val stageTop = s0[1] - r0[1]
        val stageBottom = stageTop + stage.height
        card.measure(View.MeasureSpec.makeMeasureSpec(root.width - dp(20), View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val h = card.measuredHeight
        var y = bottom + dp(6)
        if (y + h > stageBottom) {
            y = top - h - dp(6)
            if (y < stageTop) y = (stageBottom - h).coerceAtLeast(stageTop)
        }
        card.translationY = y.toFloat()
    }

    private fun readerCompact(shown: String, meaning: String, level: Int?, save: (Int) -> Unit) {
        val t = rTheme()
        val card = rTipCard ?: return
        rCloseLookup()                                          // the full sheet and its dimming go away
        readerSync()                                            // the selection is what the card is placed by
        card.removeAllViews()
        card.background = GradientDrawable().apply { setColor(t.sheet); setStroke(dp(1), t.edge); cornerRadius = dp(14).toFloat() }
        card.setPadding(dp(14), dp(8), dp(14), dp(4))
        compactTip(card, shown, meaning, level, t.ink, t.mut, { if (it >= 5) t.edge else solid(it, t.sheet) }, save,
            { tipFull = true; tipRedo?.invoke() }, { closeTip() }, rFace(true))
        rPlaceTip()
        card.visibility = View.VISIBLE
    }

    private fun rSheet(t: RTheme, content: LinearLayout): View {
        content.setPadding(dp(18), dp(14), dp(18), dp(18))
        val r = dp(18).toFloat()
        return CappedScroll(this).apply {
            isVerticalScrollBarEnabled = false
            background = GradientDrawable().apply { setColor(t.sheet); setStroke(dp(1), t.edge); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
            isClickable = true                                  // taps on the sheet don't reach the page
            visibility = View.GONE
            addView(content)
        }
    }

    private fun rRow(t: RTheme, name: String, control: View, grow: Boolean = true) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(12), 0, dp(12))
        addView(label(name, 14f, t.mut).apply { minWidth = dp(78) })
        if (grow) addView(control, LinearLayout.LayoutParams(0, -2, 1f))
        else addView(FrameLayout(this@MainActivity).apply { addView(control, FrameLayout.LayoutParams(dp(46), dp(26), Gravity.END)) }, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun rSeg(t: RTheme, names: List<String>, picked: () -> Int, pick: (Int) -> Unit): LinearLayout {
        val box = LinearLayout(this).apply {
            background = GradientDrawable().apply { setColor(Color.TRANSPARENT); cornerRadius = dp(10).toFloat(); setStroke(dp(1), t.edge) }
            clipToOutline = true
        }
        val chips = names.map { label(it, 13f, t.mut).apply { gravity = Gravity.CENTER; setPadding(dp(4), dp(8), dp(4), dp(8)) } }
        fun paintChips() = chips.forEachIndexed { i, c ->
            val on = i == picked()
            c.setBackgroundColor(if (on) t.ac else Color.TRANSPARENT)
            c.setTextColor(if (on) t.bg else t.mut)
            c.typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        chips.forEachIndexed { i, c -> c.setOnClickListener { pick(i); paintChips() }; box.addView(c, LinearLayout.LayoutParams(0, -2, 1f)) }
        paintChips()
        return box
    }

    private fun rSlider(t: RTheme, min: Int, max: Int, now: Int, change: (Int) -> Unit) = SeekBar(this).apply {
        this.max = max - min
        progress = (now - min).coerceIn(0, max - min)
        progressTintList = ColorStateList.valueOf(t.ac); thumbTintList = ColorStateList.valueOf(t.ac)
        progressBackgroundTintList = ColorStateList.valueOf(t.edge)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar, v: Int, user: Boolean) { if (user) change(min + v) }
            override fun onStartTrackingTouch(b: SeekBar) {}
            override fun onStopTrackingTouch(b: SeekBar) {}
        })
    }

    private fun rToggle(t: RTheme, start: Boolean, change: (Boolean) -> Unit): View {
        var on = start
        val thumb = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) } }
        return FrameLayout(this).apply {
            background = round(if (on) t.ac else t.edge, 13)
            addView(thumb, FrameLayout.LayoutParams(dp(20), dp(20)).apply { setMargins(dp(3), dp(3), 0, 0) })
            thumb.translationX = if (on) dp(20).toFloat() else 0f
            setOnClickListener {
                on = !on
                background = round(if (on) t.ac else t.edge, 13)
                thumb.animate().translationX(if (on) dp(20).toFloat() else 0f).setDuration(200).start()
                change(on)
            }
        }
    }

    // the "Aa" sheet
    private fun rSettingsBox(t: RTheme): LinearLayout {
        val box = column()
        box.addView(label("READING", 12f, t.mut).apply { typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.14f; setPadding(0, 0, 0, dp(12)) })
        val swatches = LinearLayout(this)
        rThemes.forEach { th ->
            val on = th.key == t.key
            swatches.addView(column().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                addView(FrameLayout(this@MainActivity).apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.TRANSPARENT); if (on) setStroke(dp(2), t.ac) }
                    addView(View(this@MainActivity).apply {
                        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(th.bg); setStroke(dp(2), t.edge) }
                    }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
                }, LinearLayout.LayoutParams(dp(52), dp(52)))
                addView(label(th.name, 11f, if (on) t.ink else t.mut).apply { setPadding(0, dp(5), 0, 0) })
                setOnClickListener { if (!on) { prefs.edit().putString("rTheme", th.key).apply(); readerScreen(rStem, true, reader?.anchor() ?: -1) } }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        box.addView(swatches)
        val soon = { handler.removeCallbacks(rApplyTask); handler.postDelayed(rApplyTask, 60) }
        box.addView(rRow(t, "Font", rSeg(t, listOf("Serif", "Sans", "Mono"), { prefs.getInt("rFont", 0) }) { prefs.edit().putInt("rFont", it).apply(); rApply() }))
        box.addView(rRow(t, "Size", rSlider(t, 16, 32, prefs.getInt("rSize", 21)) { prefs.edit().putInt("rSize", it).apply(); soon() }))
        box.addView(rRow(t, "Spacing", rSlider(t, 25, 40, Math.round(prefs.getFloat("rLh", 1.55f) * 20f)) { prefs.edit().putFloat("rLh", it / 20f).apply(); soon() }))
        box.addView(rRow(t, "Margins", rSlider(t, 6, 22, prefs.getInt("rMargin", 26) / 2) { prefs.edit().putInt("rMargin", it * 2).apply(); soon() }))
        if (book == null) box.addView(rRow(t, "Layout", rSeg(t, listOf("Paged", "Scroll"), { if (prefs.getBoolean("rPaged", false)) 0 else 1 }) { prefs.edit().putBoolean("rPaged", it == 0).apply(); rApply() }))
        box.addView(rRow(t, "Justify", rToggle(t, prefs.getBoolean("rJustify", true)) { prefs.edit().putBoolean("rJustify", it).apply(); rApply() }, false))
        box.addView(rRow(t, "Follow audio", rToggle(t, prefs.getBoolean("rFollow", true)) { prefs.edit().putBoolean("rFollow", it).apply() }, false))
        return box
    }

    private fun rApply() {
        val t = rTheme()
        val r = reader ?: return
        val m = dp(prefs.getInt("rMargin", 26))
        r.style(rFace(false), rFace(true), sp(prefs.getInt("rSize", 21)), prefs.getFloat("rLh", 1.55f), m.toFloat(),
            prefs.getBoolean("rJustify", true), book != null || prefs.getBoolean("rPaged", false), t.ink, t.mut, t.hl)
        rPg?.let { v -> (v.layoutParams as FrameLayout.LayoutParams).let { it.leftMargin = m; v.layoutParams = it } }
        rPc?.let { v -> (v.layoutParams as FrameLayout.LayoutParams).let { it.rightMargin = m; v.layoutParams = it } }
    }

    // the word lookup: the same levels as the other themes, as a sheet from the bottom
    private fun readerLookup(shown: String, meaning: String, level: Int?, phrase: Term?, save: (Int) -> Unit, onPhrase: () -> Unit) {
        val t = rTheme()
        if (!tipFull) { readerCompact(shown, meaning, level, save); return }
        val box = rLookupBox ?: return
        box.removeAllViews()
        box.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label(shown, 26f, t.ink).apply { typeface = rFace(true) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(label("Compact ⌃", 13f, t.mut).apply { setPadding(dp(10), dp(6), 0, dp(6)); setOnClickListener { tipFull = false; tipRedo?.invoke() } })
        })
        val mv = label(meaning.ifEmpty { "No definition found. Tap another word to extend." }, 17f, t.ink).apply { setPadding(0, dp(2), 0, dp(14)) }
        mv.measure(View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.widthPixels - dp(36), View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val tall = (resources.displayMetrics.heightPixels * 0.34f).toInt()
        box.addView(ScrollView(this).apply { addView(mv) }, LinearLayout.LayoutParams(-1, mv.measuredHeight.coerceIn(dp(40), tall)))
        box.addView(label("Tap a level to save (1 = new, 5 = known)", 12f, t.mut).apply { setPadding(0, 0, 0, dp(6)) })
        box.addView(LinearLayout(this).apply {
            (1..5).forEach { n ->
                val cur = level == n
                addView(SquareText(this@MainActivity).apply {
                    text = if (cur) "$n ✓" else "$n"
                    textSize = 17f; setTextColor(if (n <= 2) Color.BLACK else t.ink); gravity = Gravity.CENTER
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (n >= 5) t.edge else solid(n, t.sheet)); if (cur) setStroke(dp(2), t.ink) }
                    setOnClickListener { save(n) }
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(5), dp(4), dp(5), dp(4)) })
            }
        })
        fun rbtn(name: String, go: () -> Unit) = label(name, 14f, t.ink).apply {
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; setPadding(0, dp(11), 0, dp(11))
            background = round(Color.TRANSPARENT, 10).apply { setStroke(dp(1), t.edge) }
            setOnClickListener { go() }
        }
        box.addView(LinearLayout(this).apply {
            addView(rbtn(if (level == 0) "Ignored ✓" else "Ignore") { save(0) }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(5) })
            addView(rbtn("Close") { closeTip() }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(5) })
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        if (phrase != null) box.addView(label("Phrase: ${phrase.parts.joinToString(" ")} ›", 14f, 0xFF4DA6E8.toInt()).apply {
            setPadding(0, dp(12), 0, 0); setOnClickListener { onPhrase() }
        })
        rShow(rLookup, false)                                   // dims the page but lets taps through, so more words can be added to a phrase
    }

    // the lesson screen of the Reader theme
    private fun readerScreen(stem: String, settingsOpen: Boolean = false, anchor: Int = -1) {
        rStem = stem
        list = null
        rFirstReveal = true
        val t = rTheme()
        val root = FrameLayout(this).apply { setBackgroundColor(t.bg) }
        val col = column()

        // top bar: back, title, Aa
        val back = FrameLayout(this).apply {
            contentDescription = "Back"
            addView(icon(R.drawable.ic_chev, t.ink), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            setOnClickListener { onBackPressed() }
        }
        val title = label(stem, 12f, t.mut).apply {
            gravity = Gravity.CENTER; isAllCaps = true; letterSpacing = 0.14f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        val aa = label("Aa", 18f, t.ink).apply {
            gravity = Gravity.CENTER; typeface = rFace(true); contentDescription = "Text settings"
            setOnClickListener { rShow(rSettings, true) }
        }
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), 0, dp(8), 0); setBackgroundColor(t.bg)
            addView(back, LinearLayout.LayoutParams(dp(42), dp(42)))
            if (book != null) addView(View(this@MainActivity), LinearLayout.LayoutParams(dp(42), dp(42)))
            addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            addView(aa, LinearLayout.LayoutParams(dp(42), dp(42)))
            if (book != null) addView(FrameLayout(this@MainActivity).apply {
                contentDescription = "Chapters"
                addView(icon(R.drawable.ic_menu, t.ink), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
                setOnClickListener { chapterList() }
            }, LinearLayout.LayoutParams(dp(42), dp(42)))
        }
        col.addView(top, LinearLayout.LayoutParams(-1, dp(50)))
        val chrome = mutableListOf<View>(top)
        queueLabel = null
        if (Playback.queue != null) {
            val info = label("", 11f, t.mut).apply { gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), dp(4)) }
            queueLabel = info; chrome.add(info); col.addView(info); showQueueInfo()
        }

        // the page
        val rv = ReaderView(this)
        reader = rv
        rv.anchorOff = anchor.coerceAtLeast(0)
        rv.quick = book != null
        rv.setContent(rText, rParas)
        val sv = ScrollView(this).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER }
        sv.addView(rv, FrameLayout.LayoutParams(-1, -2))
        rv.scroller = sv
        sv.setOnScrollChangeListener { _, _, _, _, _ -> rv.scrolled(); if (rTipCard?.visibility == View.VISIBLE) rPlaceTip() }
        val hint = label("", 12f, Color.WHITE).apply { background = round(0xB3000000.toInt(), 20); setPadding(dp(12), dp(6), dp(12), dp(6)); alpha = 0f }
        rHintView = hint
        val stage = FrameLayout(this)
        rStage = stage
        stage.addView(sv, FrameLayout.LayoutParams(-1, -1))
        stage.addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL))
        stage.addOnLayoutChangeListener { _, l, tp, r, b, _, _, _, _ ->
            rv.setViewport(r - l, b - tp)
            val lp = hint.layoutParams as FrameLayout.LayoutParams
            val m = ((b - tp) * 0.38f).toInt()
            if (lp.topMargin != m) { lp.topMargin = m; hint.post { hint.requestLayout() } }
        }
        col.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))

        // footer: page, progress line, percent
        val foot = FrameLayout(this)
        val bar = View(this).apply { setBackgroundColor(t.ac); pivotX = 0f; scaleX = 0f }
        val pg = label("", 11f, t.mut).apply { letterSpacing = 0.05f }
        val pc = label("", 11f, t.mut).apply { letterSpacing = 0.05f }
        foot.addView(bar, FrameLayout.LayoutParams(-1, dp(2), Gravity.TOP))
        foot.addView(pg, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.START))
        foot.addView(pc, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.END))
        rPg = pg; rPc = pc
        rv.onProgress = { f, text ->
            pg.text = book?.let { "Chapter ${it.at + 1}/${it.chapters.size} · $text" } ?: text; pc.text = "${Math.round(f * 100)}%"; bar.animate().scaleX(f).setDuration(250).start()
            book?.let { b -> if (player == null && b.at == b.chapters.indexOfLast { !it.list } && (f >= 0.99f || text == "Page 1 of 1")) bookFinished() }
        }
        col.addView(foot, LinearLayout.LayoutParams(-1, dp(30)))

        // player: seek bar and the usual controls
        val bottom = column().apply { setBackgroundColor(t.bg) }
        bottom.addView(View(this).apply { setBackgroundColor(t.edge) }, LinearLayout.LayoutParams(-1, dp(1)))
        if (player != null) {
            addSeekBar(bottom, t.ac, t.edge)
            bottom.addView(controls(t.ac, t.mut, true))
        }
        rPlayer = bottom; chrome.add(bottom)
        col.addView(bottom)
        rChrome = chrome; rBare = false
        root.addView(col, FrameLayout.LayoutParams(-1, -1))

        // sheets
        val scrim = View(this).apply { setBackgroundColor(0x66000000); alpha = 0f; visibility = View.GONE
            setOnClickListener { rHideAll(); if (selLine >= 0) closeTip() } }
        val settingsSheet = rSheet(t, rSettingsBox(t))
        val lookupBox = column()
        val lookupSheet = rSheet(t, lookupBox)
        rLookupBox = lookupBox
        val tipCard = column().apply { visibility = View.GONE; isClickable = true; elevation = dp(8).toFloat() }
        root.addView(tipCard, FrameLayout.LayoutParams(-1, -2).apply { leftMargin = dp(10); rightMargin = dp(10) })
        rTipCard = tipCard
        root.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        root.addView(settingsSheet, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        root.addView(lookupSheet, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        rScrim = scrim; rSettings = settingsSheet; rLookup = lookupSheet

        rv.onWordTap = { off -> readerWord(off) }
        rv.onBlank = { if (selLine >= 0) { closeTip(); true } else if (rSettings?.visibility == View.VISIBLE) { rHideAll(); true } else false }
        rv.onCenter = { rToggleChrome() }
        rv.onSlide = { if (selLine >= 0) closeTip(); rHideAll() }
        rv.onEdge = { d -> book?.let { goChapter(it.at + d, d < 0 && rv.paged) } }
        rv.onHold = { off -> readerHold(off) }

        window.statusBarColor = t.bg
        window.navigationBarColor = t.bg
        lightBars(!rDark(t))
        setContentView(root)
        rApply()
        rMarksFor = null
        readerSync()
        readerCurrent(current, anchor < 0)
        if (settingsOpen) { settingsSheet.visibility = View.VISIBLE; scrim.visibility = View.VISIBLE; scrim.alpha = 1f; scrim.isClickable = true }
        if (book != null && !prefs.getBoolean("bookGuide", false)) bookGuide(root)
        else if (prefs.getBoolean("rPaged", false) && !prefs.getBoolean("rHint", false)) {   // the page-turn hint only makes sense in Paged layout
            prefs.edit().putBoolean("rHint", true).apply()
            handler.postDelayed({ rHint("Tap the right edge to turn the page") }, 600)
        }
    }

    private fun lookup(tapped: String) {
        if (player?.isPlaying == true) toggle()
        for (w in forms(tapped.lowercase().replace('’', '\''))) {
            val defs = definitions(w)
            if (defs.isEmpty() && portuguese(w).isEmpty()) continue
            wordDialog(w, defs)
            return
        }
        wordDialog(tapped.lowercase(), "No definition found. You can still save the word.")
    }

    private fun definitions(w: String): String {
        val defs = mutableListOf<String>()
        db.rawQuery("SELECT s.definition, (SELECT text FROM example e WHERE e.sense_id = s.id ORDER BY idx LIMIT 1) " +
            "FROM word w JOIN sense s ON s.word_id = w.id WHERE w.word = ? COLLATE NOCASE ORDER BY s.idx LIMIT 4", arrayOf(w)).use {
            while (it.moveToNext()) defs.add("• " + it.getString(0) + (it.getString(1)?.let { e -> "\n   “$e”" } ?: ""))
        }
        return defs.joinToString("\n\n")
    }

    private fun wordDialog(w: String, stored: String, single: String? = null) {
        val meaning = stored.ifBlank { definitions(w) }
        val old = saved.optJSONObject(w)
        val body = column().apply { setPadding(48, 16, 48, 16) }
        body.addView(TextView(this).apply { text = "Tap a level to save (1 = new, 5 = known)" })
        val levels = mutableListOf<View>()
        val dialog = AlertDialog.Builder(this).setTitle(w).setNegativeButton("Close", null)
            .setView(ScrollView(this).apply { addView(body) })
            .apply { if (single != null) setNeutralButton("Word: $single") { _, _ -> lookup(single) } }.create()
        (1..5).forEach { n ->
            val mark = if (old != null && old.optInt("level", 1) == n) "✓" else ""
            levels.add(button("$n$mark") {
                put("words", w, JSONObject().put("def", meaning).put("level", n)
                    .put("lesson", old?.optString("lesson") ?: key).put("at", System.currentTimeMillis()))
                saved = merged()
                refresh()
                if (!inLesson) browse()
                dialog.dismiss()
                toast("Saved “$w” at level $n")
            }.apply { setPadding(0, 0, 0, 0); setBackgroundColor(solid(n)); setTextColor(if (n <= 2) Color.BLACK else ink) })
        }
        body.addView(row(*levels.toTypedArray()))
        body.addView(button(if (old?.optInt("level", 1) == 0) "Ignored ✓" else "Ignore") {
            put("words", w, JSONObject().put("def", meaning).put("level", 0).put("lesson", old?.optString("lesson") ?: key)
                .put("at", System.currentTimeMillis()))
            saved = merged()
            refresh()
            if (!inLesson) browse()
            dialog.dismiss()
        })
        body.addView(TextView(this).apply { text = listOf(portuguese(w), meaning).filter { it.isNotEmpty() }.joinToString("\n\n"); textSize = 16f; setPadding(0, 24, 0, 0) })
        dialog.show()
    }

    // a row of pill options; the picked one is filled green
    private fun segmented(options: List<String>, picked: () -> Int, faces: List<Typeface?> = emptyList(), pick: (Int) -> Unit): LinearLayout {
        val box = LinearLayout(this).apply { background = round(page, 12).apply { setStroke(dp(1), edge) }; setPadding(dp(3), dp(3), dp(3), dp(3)) }
        val chips = options.mapIndexed { i, name ->
            label(name, 14f, ink).apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(10), dp(8), dp(10)); faces.getOrNull(i)?.let { typeface = it } }
        }
        fun paintChips() = chips.forEachIndexed { i, c ->
            val on = i == picked()
            c.background = if (on) round(soft, 9).apply { setStroke(dp(1), green) } else null
            c.setTextColor(if (on) green else muted)
            c.typeface = Typeface.create(c.typeface, if (on) Typeface.BOLD else Typeface.NORMAL)
        }
        chips.forEachIndexed { i, c ->
            c.setOnClickListener { pick(i); paintChips() }
            box.addView(c, LinearLayout.LayoutParams(0, -2, 1f))
        }
        paintChips()
        return box
    }

    private fun fontDialog() {
        val body = column().apply { setPadding(dp(20), dp(8), dp(20), dp(4)) }
        var previewMidnight = chosenTheme == 0                   // which spacing the preview shows
        val sample = TextView(this).apply {
            text = "The quick brown fox jumps over the lazy dog. This is how your lesson text will look on the page."
            setTextColor(ink)
        }
        val previewTag = label("", 11f, muted).apply { setPadding(0, 0, 0, dp(6)) }
        val sizeValue = label("", 15f, ink).apply { typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER }
        val midValue = label("", 13f, green).apply { typeface = Typeface.DEFAULT_BOLD }
        fun refresh() {
            sample.textSize = prefs.getInt("size", 24).toFloat()
            sample.typeface = fonts[fontIndex()].second
            sample.setLineSpacing(0f, if (previewMidnight) midnightSpacing() else otherSpacing())
            previewTag.text = if (previewMidnight) "PREVIEW · MIDNIGHT SPACING" else "PREVIEW · SIGNATURE / FOCUS SPACING"
            sizeValue.text = "${prefs.getInt("size", 24)}"
            midValue.text = "%.2f×".format(midnightSpacing())
            this@MainActivity.refresh()
        }
        fun section(title: String, hint: String? = null) = column().apply {
            setPadding(0, dp(18), 0, dp(8))
            addView(label(title.uppercase(), 11f, muted).apply { typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.08f })
            hint?.let { addView(label(it, 12f, muted).apply { setPadding(0, dp(2), 0, 0) }) }
        }
        fun step(delta: Int) = label(if (delta < 0) "A−" else "A+", 16f, green).apply {
            gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
            background = round(soft, 12)
            setOnClickListener { prefs.edit().putInt("size", (prefs.getInt("size", 24) + delta).coerceIn(12, 32)).apply(); refresh() }
        }

        // preview
        body.addView(column().apply {
            background = round(page, 14).apply { setStroke(dp(1), edge) }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(previewTag); addView(sample)
        })

        // size
        body.addView(section("Size"))
        body.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(step(-2), LinearLayout.LayoutParams(dp(56), dp(44)))
            addView(sizeValue, LinearLayout.LayoutParams(0, -2, 1f))
            addView(step(2), LinearLayout.LayoutParams(dp(56), dp(44)))
        })

        // font
        body.addView(section("Font"))
        body.addView(segmented(fonts.map { it.first }, { fontIndex() }, fonts.map { it.second }) { prefs.edit().putInt("font", it).apply(); refresh() })

        // Midnight line spacing: fine control, 1.00x to 2.40x
        body.addView(section("Midnight line spacing"))
        body.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label("Tight", 12f, muted))
            addView(SeekBar(this@MainActivity).apply {
                max = 28
                progress = Math.round((midnightSpacing() - 1f) / 0.05f).coerceIn(0, 28)
                progressTintList = ColorStateList.valueOf(green)
                thumbTintList = ColorStateList.valueOf(green)
                progressBackgroundTintList = ColorStateList.valueOf(edge)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(b: SeekBar, v: Int, user: Boolean) {
                        if (!user) return
                        prefs.edit().putFloat("spacingMidnight", 1f + v * 0.05f).apply()
                        previewMidnight = true; refresh()
                    }
                    override fun onStartTrackingTouch(b: SeekBar) {}
                    override fun onStopTrackingTouch(b: SeekBar) {}
                })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(label("Wide", 12f, muted))
            addView(midValue.apply { setPadding(dp(12), 0, 0, 0) })
        })

        // Signature / Focus spacing
        val presets = listOf("Tight" to 1f, "Medium" to 1.3f, "Wide" to 1.6f)
        body.addView(section("Signature and Focus spacing"))
        body.addView(segmented(presets.map { it.first }, { presets.indexOfFirst { Math.abs(it.second - otherSpacing()) < 0.01f }.let { i -> if (i < 0) 0 else i } }) {
            prefs.edit().putFloat("spacing", presets[it].second).apply()
            previewMidnight = false; refresh()
        })

        refresh()
        val dialog = AlertDialog.Builder(this).setTitle("Text settings")
            .setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton("Done", null).create()
        dialog.window?.setBackgroundDrawable(round(surface, 20))
        dialog.setOnDismissListener { if (tab == 4) browse() }
        dialog.show()
    }

    private fun android.content.SharedPreferences.obj(name: String) = JSONObject(getString(name, "{}")!!)
    private fun put(name: String, k: String, v: JSONObject) =
        prefs.edit().putString(name, prefs.obj(name).put(k, v).toString()).apply()
    private val dayFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
    private var pending = 0L
    private var lastTick = 0L

    private fun today(): JSONObject {
        val all = prefs.obj("stats")
        val key = dayFormat.format(java.util.Date())
        return (all.optJSONObject(key) ?: JSONObject().put("ms", 0L).put("done", JSONArray())).also { all.put(key, it); statsCache = all }
    }
    private var statsCache = JSONObject()
    private fun saveStats() { prefs.edit().putString("stats", statsCache.toString()).apply() }

    // listening time is counted while the audio plays; lessons count when they reach the end
    private fun flushStats() {
        if (pending <= 0) return
        val day = today()
        day.put("ms", day.optLong("ms") + pending)
        pending = 0
        saveStats()
        val dayKey = dayFormat.format(java.util.Date())
        if (day.optLong("ms") >= goalMinutes() * 60000L && !day.optBoolean("met")) { day.put("met", true); saveStats() }
        if (day.optLong("ms") >= goalMinutes() * 60000L && prefs.getString("goalDay", "") != dayKey) {
            prefs.edit().putString("goalDay", dayKey).apply()   // once per day
            toast("Daily goal reached 🎉")
        }
    }

    private fun markDone() {
        flushStats()
        val day = today()
        val done = day.getJSONArray("done")
        if ((0 until done.length()).none { done.getString(it) == key }) done.put(key)
        saveStats()
    }

    private fun savePosition() {
        flushStats()
        val b = book
        if (player == null) { if (b != null) saveBook(b); return }
        try {
            player?.let { val done = it.currentPosition > it.duration - 2000
                put("pos", key, JSONObject().put("ms", if (done) 0 else it.currentPosition).put("dur", it.duration).put("done", done).put("at", System.currentTimeMillis())
                    .apply { if (b != null) { put("chapter", b.at); reader?.let { r -> put("offset", r.anchor()) } } }) }
        } catch (e: IllegalStateException) { }                  // the player was already released
    }
    // end = false: only the player goes (another lesson is about to open); true: the lesson is over, service and notification too
    private fun close(end: Boolean = true) {
        tip?.dismiss(); tip = null; selLine = -1; savePosition(); readerDetach(); handler.removeCallbacks(tick)
        book = null
        if (end) Playback.release() else Playback.drop()
        playIcon = null; seekBar = null; queueLabel = null
        window.decorView.keepScreenOn = false
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val u = data?.data ?: return
        if (result != RESULT_OK) return
        try {
            when (request) {
                1 -> {
                    contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    prefs.edit().putString("tree", u.toString()).apply()
                    open(u)
                }
                4 -> {
                    contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    prefs.edit().putString("folders", JSONArray((folders() + u.toString()).distinct()).toString()).apply()
                    foldersWindow()
                }
                2 -> {
                    val json = if (exportStats) statsFile() else JSONObject().put("format", "lore-player").put("words", prefs.obj("words")).put("pos", prefs.obj("pos"))
                    contentResolver.openOutputStream(u, "wt")!!.use { it.write(json.toString().toByteArray()) }
                    toast(if (exportStats) "Stats saved" else "Data saved")
                }
                3 -> {
                    val json = JSONObject(contentResolver.openInputStream(u)!!.bufferedReader().use { it.readText() })
                    require(json.optString("format") in listOf("lore-player", "lore-player-stats")) { "not a COMPANION backup" }
                    // merge: for each word and lesson, the newer entry wins
                    for (name in listOf("words", "pos")) {
                        val mine = prefs.obj(name)
                        val theirs = json.optJSONObject(name) ?: continue
                        for (k in theirs.keys()) {
                            val t = theirs.getJSONObject(k)
                            if (t.optLong("at") > (mine.optJSONObject(k)?.optLong("at") ?: 0L)) mine.put(k, t)
                        }
                        prefs.edit().putString(name, mine.toString()).apply()
                    }
                    val mine = prefs.obj("stats")
                    json.optJSONObject("stats")?.let { theirs ->
                        for (k in theirs.keys()) {
                            val t = theirs.getJSONObject(k)
                            val m = mine.optJSONObject(k) ?: JSONObject().put("ms", 0L).put("done", JSONArray())
                            val done = linkedSetOf<String>()
                            for (o in listOf(m, t)) o.optJSONArray("done")?.let { a -> for (i in 0 until a.length()) done.add(a.getString(i)) }
                            mine.put(k, JSONObject().put("ms", maxOf(m.optLong("ms"), t.optLong("ms"))).put("done", JSONArray(done.toList()))
                                .put("met", m.optBoolean("met") || t.optBoolean("met")))
                        }
                    }
                    prefs.edit().putString("stats", mine.toString()).apply()
                    saved = merged()
                    toast("Backup imported")
                }
            }
        } catch (e: Exception) { toast("Failed: ${e.message}") }
    }
}

class Under(val color: Int)

// a TextView that is as tall as it is wide, so a round background is a circle
class SquareText(context: android.content.Context) : TextView(context) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) = super.onMeasure(widthSpec, widthSpec)
}

class TermText(context: android.content.Context) : TextView(context) {
    private val pen = android.graphics.Paint()
    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val t = text as? Spanned ?: return
        val l = layout ?: return
        pen.strokeWidth = 2.5f * resources.displayMetrics.density
        for (u in t.getSpans(0, t.length, Under::class.java)) {
            val a = t.getSpanStart(u)
            val b = t.getSpanEnd(u)
            for (line in l.getLineForOffset(a)..l.getLineForOffset(b)) {
                val x1 = if (line == l.getLineForOffset(a)) l.getPrimaryHorizontal(a) else l.getLineLeft(line)
                val x2 = if (line == l.getLineForOffset(b)) l.getPrimaryHorizontal(b) else l.getLineRight(line)
                val y = l.getLineBaseline(line) + 5 * resources.displayMetrics.density
                pen.color = u.color
                canvas.drawLine(totalPaddingLeft + x1, totalPaddingTop + y, totalPaddingLeft + x2, totalPaddingTop + y, pen)
            }
        }
    }
}
