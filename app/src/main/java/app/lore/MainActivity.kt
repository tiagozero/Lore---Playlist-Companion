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
import android.widget.*
import org.json.JSONObject

class Doc(val id: String, val name: String, val dir: Boolean)
class Line(val start: Int, val end: Int, val text: String)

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
    private var tree: Uri? = null
    private var saved = JSONObject()                            // saved words, cached for highlighting
    private val yellow = Color.parseColor("#FFD51F")            // same as the PC app: saved words
    private val blue = Color.parseColor("#6EC1FF")              // new words
    private val levelColors = List(4) { yellow }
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
    private val stack = mutableListOf<Pair<String, String>>()   // folder id, name
    private var player: MediaPlayer? = null
    private var key = ""                                        // lesson path inside the chosen folder
    private var lines = listOf<Line>()
    private var current = -1
    private var speed = 1f
    private var repeat = false
    private var list: ListView? = null
    private var playButton: Button? = null
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { follow(); handler.postDelayed(this, 250) }
    }

    override fun onCreate(state: Bundle?) {
        setTheme(R.style.Lore)
        super.onCreate(state)
        tab = state?.getInt("tab") ?: 0
        saved = merged()
        prefs.getString("tree", null)?.let { open(Uri.parse(it)) } ?: browse()
    }
    override fun onSaveInstanceState(out: Bundle) { out.putInt("tab", tab); super.onSaveInstanceState(out) }
    override fun onPause() { clearSelection(); savePosition(); super.onPause() }
    override fun onDestroy() { close(); super.onDestroy() }
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (selLine >= 0) clearSelection()
        else if (player != null) { close(); browse() }
        else if (tab != 0) { tab = 0; browse() }
        else if (stack.size > 1) { stack.removeAt(stack.lastIndex); browse() }
        else super.onBackPressed()
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row(vararg v: View) = LinearLayout(this).apply { v.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f)) } }
    private fun button(label: String, action: (Button) -> Unit) = Button(this).apply { text = label; setOnClickListener { action(this) } }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun open(uri: Uri) {
        tree = uri
        stack.clear(); stack.add(DC.getTreeDocumentId(uri) to "Lessons")
        browse()
    }

    private fun children(id: String): List<Doc> {
        val out = mutableListOf<Doc>()
        val cols = arrayOf(DC.Document.COLUMN_DOCUMENT_ID, DC.Document.COLUMN_DISPLAY_NAME, DC.Document.COLUMN_MIME_TYPE)
        try {
            contentResolver.query(DC.buildChildDocumentsUriUsingTree(tree!!, id), cols, null, null, null)?.use {
                while (it.moveToNext()) out.add(Doc(it.getString(0), it.getString(1), it.getString(2) == DC.Document.MIME_TYPE_DIR))
            }
        } catch (e: Exception) { toast("Can't read the folder. Choose it again.") }
        // natural order: 2 before 10
        return out.sortedBy { d -> Regex("\\d+").replace(d.name.lowercase()) { it.value.padStart(8, '0') } }
    }

    private val themes = arrayOf("Midnight", "Karaoke", "Focus")
    private val theme get() = prefs.getInt("theme", 0)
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
    private fun focused() = theme == 2 && lines.any { it.start >= 0 }

    private fun paint(root: View) {
        root.setBackgroundColor(page)
        window.statusBarColor = page
        window.navigationBarColor = page
    }

    private fun themeDialog() {
        AlertDialog.Builder(this).setTitle("Theme").setSingleChoiceItems(themes, theme) { d, i ->
            prefs.edit().putInt("theme", i).apply()
            d.dismiss()
            recreate()
        }.show()
    }

    private var tab = 0
    private var filter = 0                                      // vocabulary level, 0 = all
    private var fromPlaylist = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun round(color: Int, radius: Int = 14) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun label(t: String, size: Float, color: Int) = TextView(this).apply { text = t; textSize = size; setTextColor(color) }
    private fun icon(res: Int, color: Int) = ImageView(this).apply {
        setImageResource(res); setColorFilter(color); scaleType = ImageView.ScaleType.FIT_CENTER
    }

    private fun card(into: LinearLayout, image: Int, title: String, sub: String, action: String,
                     pct: Int? = null, hold: (() -> Unit)? = null, tap: () -> Unit) {
        val c = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = round(surface).apply { setStroke(dp(1), edge) }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { tap() }
            hold?.let { h -> setOnLongClickListener { h(); true } }
        }
        c.addView(icon(image, green).apply { background = round(soft, 12); setPadding(dp(10), dp(10), dp(10), dp(10)) },
            LinearLayout.LayoutParams(dp(42), dp(42)))
        val text = column().apply { setPadding(dp(12), 0, dp(12), 0) }
        text.addView(label(title, 15f, ink).apply { typeface = Typeface.DEFAULT_BOLD })
        if (sub.isNotEmpty()) text.addView(label(sub, 12f, muted))
        if (pct != null) text.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            progress = pct
            progressTintList = ColorStateList.valueOf(green)
            progressBackgroundTintList = ColorStateList.valueOf(muted)
        }, LinearLayout.LayoutParams(-1, dp(12)))
        c.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        c.addView(label(action, 13f, green).apply {
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            background = round(soft, 22); setPadding(dp(12), 0, dp(12), 0)
        }, LinearLayout.LayoutParams(-2, dp(44)))
        into.addView(c, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
    }

    private fun lessonCard(into: LinearLayout, k: String, name: String, hold: () -> Unit, tap: () -> Unit) {
        val pos = prefs.obj("pos").optJSONObject(k)
        val ms = pos?.optInt("ms") ?: 0
        val length = pos?.optInt("dur") ?: 0
        val pct = if (pos?.optBoolean("done") == true) 100 else if (length > 0) (ms * 100L / length).toInt() else 0
        val count = saved.keys().asSequence().count { saved.getJSONObject(it).optString("lesson") == k }
        val course = k.substringBeforeLast('/', "Lesson").substringAfterLast('/')
        card(into, R.drawable.ic_mic, name.dropLast(4), "$course · $count words",
            if (ms > 0) "Continue" else "Play", pct, hold, tap)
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
        val root = tree ?: return
        try {
            val dir = children(DC.getTreeDocumentId(root)).firstOrNull { it.dir && it.name.equals("Terms", true) }
            var json: Pair<String, Long>? = null
            var csv: Pair<String, Long>? = null
            val cols = arrayOf(DC.Document.COLUMN_DOCUMENT_ID, DC.Document.COLUMN_DISPLAY_NAME, DC.Document.COLUMN_LAST_MODIFIED)
            if (dir != null) contentResolver.query(DC.buildChildDocumentsUriUsingTree(root, dir.id), cols, null, null, null)?.use {
                while (it.moveToNext()) {
                    val name = it.getString(1).lowercase()
                    val file = it.getString(0) to it.getLong(2)
                    if (name.endsWith(".json") && "vocabulary" in name && file.second >= (json?.second ?: 0L)) json = file
                    if (name.endsWith(".csv") && file.second >= (csv?.second ?: 0L)) csv = file
                }
            }
            val now = "$root $json $csv"
            if (now == stamp) return
            fun read(id: String) = contentResolver.openInputStream(DC.buildDocumentUriUsingTree(root, id))!!
                .bufferedReader().use { it.readText() }.removePrefix("\uFEFF")
            val words = JSONObject()
            var at = 0L
            val found = mutableListOf<Term>()
            json?.let { f ->
                val o = JSONObject(read(f.first))
                at = o.optString("exportedAt").toLongOrNull() ?: f.second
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
                val rows = read(f.first).lines().filter { it.isNotBlank() }.map { csvRow(it) }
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
        val before = stamp
        loadTerms()
        if (before != stamp) { if (player == null) browse() else refresh() }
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
            val color = if (level == null) blue else if (level < 5) yellow else continue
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

    private fun clearSelection() {
        tip?.dismiss(); tip = null
        if (selLine >= 0) { selLine = -1; transcript.notifyDataSetChanged() }
    }

    private fun select(view: TextView, line: Int, k: Int, spanEnd: Int) {
        if (player?.isPlaying == true) toggle()
        val found = matches(lines[line].text)
        if (line != selLine) {
            selLine = line
            anchor = k; selFrom = k; selTo = k
        } else if (k in selFrom..selTo) {
            if (selFrom == selTo) { clearSelection(); return }
            anchor = k; selFrom = k; selTo = k           // tap inside a phrase: just that word
        } else {
            selFrom = minOf(anchor, k); selTo = maxOf(anchor, k)
        }
        val text = lines[line].text
        val t = wordRegex.findAll(text).toList()
        val shown = text.substring(t[selFrom].range.first, t[selTo].range.last + 1)
        showTip(view, spanEnd, shown, found.firstOrNull { it.second.first() == selFrom && it.second.last() == selTo }?.first)
        transcript.notifyDataSetChanged()
    }

    private fun selectPhrase(view: TextView, offset: Int) {
        val (term, at) = matches(lines[selLine].text).firstOrNull { selFrom in it.second } ?: return
        selFrom = at.first(); selTo = at.last(); anchor = selFrom
        val text = lines[selLine].text
        val t = wordRegex.findAll(text).toList()
        showTip(view, offset, text.substring(t[selFrom].range.first, t[selTo].range.last + 1), term)
        transcript.notifyDataSetChanged()
    }

    private fun showTip(view: TextView, offset: Int, shown: String, term: Term?) {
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
            setPadding(dp(12), dp(8), dp(12), dp(10))
        }
        box.addView(row(label(shown, 17f, ink).apply { typeface = Typeface.DEFAULT_BOLD },
            label("✕", 18f, muted).apply { gravity = Gravity.END; setOnClickListener { clearSelection() } }))
        box.addView(label(meaning.ifEmpty { "No definition found. Tap another word to extend." }, 14f, ink).apply {
            maxLines = 6; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(4), 0, dp(8))
        })
        box.addView(row(*(1..5).map { n ->
            label(if (old?.optInt("level", 1) == n) "$n ✓" else "$n", 15f, Color.BLACK).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(10))
                background = round(if (n < 5) yellow else Color.LTGRAY, 8)
                setOnClickListener {
                    put("words", key, JSONObject().put("def", old?.optString("def")?.ifBlank { null } ?: meaning).put("level", n)
                        .put("lesson", this@MainActivity.key).put("at", System.currentTimeMillis()))
                    saved = merged()
                    clearSelection()
                    toast("Saved “$key” at level $n")
                }
            }
        }.toTypedArray()))
        val phraseHere = if (selFrom == selTo) matches(lines[selLine].text).firstOrNull { selFrom in it.second }?.first else null
        if (phraseHere != null) box.addView(label("Phrase: ${phraseHere.parts.joinToString(" ")} ›", 14f, blue).apply {
            setPadding(0, dp(10), 0, dp(4)); setOnClickListener { selectPhrase(view, offset) }
        })
        val width = resources.displayMetrics.widthPixels - dp(24)
        box.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val layout = view.layout ?: return
        val line = layout.getLineForOffset(offset)
        val at = IntArray(2).also { view.getLocationInWindow(it) }
        var y = at[1] + view.totalPaddingTop + layout.getLineBottom(line) + dp(6)
        if (y + box.measuredHeight > window.decorView.height)
            y = at[1] + view.totalPaddingTop + layout.getLineTop(line) - box.measuredHeight - dp(30)
        tip = PopupWindow(box, width, -2).apply { showAtLocation(window.decorView, Gravity.NO_GRAVITY, dp(12), maxOf(y, dp(8))) }
    }

    private fun browse() {
        val body = column().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val title = listOf("Home", "Playlist", "Vocabulary", "Settings")[tab]
        when (tab) {
            0 -> home(body)
            1 -> playlist(body)
            2 -> vocabulary(body)
            else -> {
                card(body, R.drawable.ic_vocab, "Import", "Merge a backup file", "Import") {
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*"), 3)
                }
                card(body, R.drawable.ic_vocab, "Export", "Words, positions, playlist", "Export") {
                    startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/json")
                        .putExtra(Intent.EXTRA_TITLE, "lore-player-backup.json"), 2)
                }
                card(body, R.drawable.ic_cap, "Folder", "Your lessons folder", "Change") {
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 1)
                }
                card(body, R.drawable.ic_settings, "Font Style", "Size, font, spacing", "Edit") { fontDialog() }
                card(body, R.drawable.ic_settings, "Theme", themes[theme], "Change") { themeDialog() }
                body.addView(label("v13", 12f, muted))
            }
        }
        val root = column()
        root.addView(label(title, 26f, ink).apply { typeface = Typeface.DEFAULT_BOLD; setPadding(dp(18), dp(18), dp(18), dp(8)) })
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(View(this).apply { setBackgroundColor(edge) }, LinearLayout.LayoutParams(-1, dp(1)))
        val icons = listOf(R.drawable.ic_home, R.drawable.ic_playlist, R.drawable.ic_vocab, R.drawable.ic_settings)
        root.addView(row(*icons.mapIndexed { i, res ->
            column().apply {
                contentDescription = listOf("Home", "Playlist", "Vocabulary", "Settings")[i]
                gravity = Gravity.CENTER_HORIZONTAL
                addView(icon(res, if (i == tab) green else muted), LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                    topMargin = dp(16); bottomMargin = dp(16)
                })
                addView(View(context).apply { setBackgroundColor(if (i == tab) green else Color.TRANSPARENT) },
                    LinearLayout.LayoutParams(-1, dp(3)))
                setOnClickListener { tab = i; browse() }
            }
        }.toTypedArray()))
        paint(root)
        setContentView(root)
    }

    private fun home(body: LinearLayout) {
        if (tree == null) {
            card(body, R.drawable.ic_cap, "Lessons folder", "Choose it to start", "Open") {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 1)
            }
            return
        }
        prefs.obj("last").optJSONObject("item")?.let { e ->
            card(body, R.drawable.ic_mic, e.getString("name").dropLast(4), "Last played", "Continue") { openSaved(e, false) }
        }
        if (stack.size > 1) card(body, R.drawable.ic_cap, stack.last().second, "Go up one folder", "Back") {
            stack.removeAt(stack.lastIndex); browse()
        }
        val folder = stack.toList()
        for (d in children(folder.last().first)) {
            if (d.dir && d.name.equals("Terms", true)) continue
            if (d.dir) card(body, R.drawable.ic_cap, d.name, "Folder", "Open") { stack.add(d.id to d.name); browse() }
            else if (d.name.endsWith(".mp3", true)) lessonCard(body, path(folder, d.name), d.name, {
                put("playlist", path(folder, d.name), entry(d, folder))
                toast("Added to playlist")
            }) { fromPlaylist = false; lesson(d, folder) }
        }
    }

    private fun path(folder: List<Pair<String, String>>, name: String) = (folder.drop(1).map { it.second } + name).joinToString("/")
    private fun entry(d: Doc, folder: List<Pair<String, String>>) = JSONObject().put("id", d.id).put("name", d.name)
        .put("folder", JSONArray(folder.map { JSONArray(listOf(it.first, it.second)) })).put("at", System.currentTimeMillis())

    private fun openSaved(e: JSONObject, queued: Boolean) {
        val f = e.getJSONArray("folder")
        fromPlaylist = queued
        lesson(Doc(e.getString("id"), e.getString("name"), false),
            (0 until f.length()).map { f.getJSONArray(it).getString(0) to f.getJSONArray(it).getString(1) })
    }

    private fun queue() = prefs.obj("playlist").let { q -> q.keys().asSequence().toList().sortedBy { q.getJSONObject(it).optLong("at") } }

    private fun playlist(body: LinearLayout) {
        val q = prefs.obj("playlist")
        if (q.length() == 0) body.addView(label("Hold a lesson on Home to add it here.", 14f, muted))
        for (k in queue()) lessonCard(body, k, q.getJSONObject(k).getString("name"), {
            q.remove(k); prefs.edit().putString("playlist", q.toString()).apply(); browse()
        }) { openSaved(q.getJSONObject(k), true) }
    }

    private fun vocabulary(body: LinearLayout) {
        body.addView(row(*(0..5).map { n ->
            label(if (n == 0) "All" else "$n", 14f, if (n == filter) green else muted).apply {
                gravity = Gravity.CENTER; setPadding(0, 24, 0, 24)
                if (n == filter) background = round(soft)
                setOnClickListener { filter = n; browse() }
            }
        }.toTypedArray()))
        val words = saved.keys().asSequence().toList().sorted()
            .filter { filter == 0 || saved.getJSONObject(it).optInt("level", 1) == filter }
        if (words.isEmpty()) body.addView(label("No saved words here yet.", 14f, muted))
        if (words.size > 200) body.addView(label("Showing 200 of ${words.size}. Pick a level to narrow it.", 14f, muted))
        else body.addView(label("${words.size} words", 14f, muted))
        for (w in words.take(200)) {
            val o = saved.getJSONObject(w)
            card(body, R.drawable.ic_vocab, w, "Level ${o.optInt("level", 1)}", "Open") { wordDialog(w, o.getString("def")) }
        }
    }

    private fun uri(d: Doc) = DC.buildDocumentUriUsingTree(tree!!, d.id)

    private fun lesson(audio: Doc, folder: List<Pair<String, String>>) {
        close()
        val siblings = children(folder.last().first)
        val stem = audio.name.dropLast(4)
        val pattern = Regex(Regex.escape(stem) + "(\\.[a-z]{2,3}([-_][a-z0-9]{2,4})?)?\\.(srt|vtt|txt)", RegexOption.IGNORE_CASE)
        val text = siblings.filter { pattern.matches(it.name) }.minByOrNull { it.name.substringAfterLast('.').lowercase() }
        try {
            lines = text?.let { d -> parse(contentResolver.openInputStream(uri(d))!!.bufferedReader().use { it.readText() }) } ?: emptyList()
            key = path(folder, audio.name)
            player = MediaPlayer().apply {
                setDataSource(this@MainActivity, uri(audio))
                prepare()
                seekTo(prefs.obj("pos").optJSONObject(key)?.optInt("ms") ?: 0)
                setOnCompletionListener {
                    playButton?.text = "Play"
                    val q = queue()
                    val next = q.getOrNull(q.indexOf(key) + 1)
                    if (fromPlaylist && next != null) handler.post { openSaved(prefs.obj("playlist").getJSONObject(next), true); toggle() }
                }
            }
        } catch (e: Exception) { close(); toast("Can't open this lesson: ${e.message}"); return }
        put("last", "item", entry(audio, folder))
        current = -1
        val root = column()
        root.addView(row(TextView(this).apply { this.text = stem; textSize = 16f; setTextColor(ink); setPadding(32, 24, 32, 8) }))
        list = ListView(this).apply {
            adapter = transcript
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(v: AbsListView, state: Int) { if (state == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) clearSelection() }
                override fun onScroll(v: AbsListView, first: Int, visible: Int, total: Int) {}
            })
        }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        if (karaoke) addSeekBar(root)
        playButton = button("Play") { toggle() }
        root.addView(row(
            button("-10s") { seek(player!!.currentPosition - 10000) },
            playButton!!,
            button("${speed}x") {
                speed = when (speed) { 1f -> 1.25f; 1.25f -> 0.75f; else -> 1f }
                it.text = "${speed}x"
                if (player!!.isPlaying) applySpeed()
            },
            button(if (repeat) "Repeat ✓" else "Repeat") { repeat = !repeat; it.text = if (repeat) "Repeat ✓" else "Repeat" }))
        if (karaoke) (root.getChildAt(root.childCount - 1) as LinearLayout).let { controls ->
            controls.setPadding(dp(4), 0, dp(4), dp(8))
            for (i in 0 until controls.childCount) (controls.getChildAt(i) as Button).apply {
                isAllCaps = false; minWidth = 0; minimumWidth = 0; setPadding(0, 0, 0, 0)
                val play = this == playButton
                background = round(if (play) green else page, 24).apply { if (!play) setStroke(dp(1), edge) }
                setTextColor(if (play) page else ink)
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(3); marginEnd = dp(3) }
            }
        }
        paint(root)
        setContentView(root)
        handler.post(tick)
    }

    private fun applySpeed() { player?.let { it.playbackParams = it.playbackParams.setSpeed(speed) } }
    private fun toggle() {
        val p = player ?: return
        if (p.isPlaying) { p.pause(); savePosition() } else { clearSelection(); p.start(); applySpeed() }
        playButton?.text = if (p.isPlaying) "Pause" else "Play"
        window.decorView.keepScreenOn = p.isPlaying
    }
    private fun seek(ms: Int) { clearSelection(); current = -1; player?.seekTo(ms.coerceAtLeast(0)) }

    private fun follow() {
        val p = player ?: return
        val now = p.currentPosition
        seekBar?.let { if (!it.isPressed) it.progress = now }
        val line = lines.getOrNull(current)
        if (repeat && p.isPlaying && line != null && line.start >= 0 && now >= line.end) { p.seekTo(line.start); return }
        val i = lines.indexOfLast { it.start in 0..now }
        if (i != current) {
            current = i
            transcript.notifyDataSetChanged()
            if (i >= 0 && !focused()) list?.smoothScrollToPositionFromTop(i, if (karaoke) list!!.height / 3 else 200)
        }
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
            val color = if (level == null) blue else if (level < 5) yellow else null
            if (color != null) s.setSpan(BackgroundColorSpan((color and 0x00FFFFFF) or 0x55000000),
                base + m.range.first, base + m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        underline(s, base, l.text)
        if (lines.indexOf(l) == selLine) {
            val t = wordRegex.findAll(l.text).toList()
            s.setSpan(BackgroundColorSpan(Color.parseColor("#1976D2")), base + t[selFrom].range.first,
                base + t[selTo].range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun refresh() { transcript.notifyDataSetChanged() }

    private fun step(d: Int) {
        var i = current + d
        while (i in lines.indices && lines[i].start < 0) i += d
        lines.getOrNull(i)?.let { if (it.start >= 0) seek(it.start) }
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

    private fun addSeekBar(root: LinearLayout) {
        seekBar = SeekBar(this).apply {
            max = player!!.duration; progress = player!!.currentPosition
            progressTintList = ColorStateList.valueOf(green); thumbTintList = ColorStateList.valueOf(green)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar, v: Int, user: Boolean) { if (user) seek(v) }
                override fun onStartTrackingTouch(b: SeekBar) {}
                override fun onStopTrackingTouch(b: SeekBar) {}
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
                textSize = prefs.getInt("size", 18).toFloat() + if (focused()) 10 else if (karaoke && on) 8 else 0
                gravity = if (focused()) Gravity.CENTER else if (karaoke) Gravity.CENTER_HORIZONTAL else Gravity.START
                minHeight = if (focused()) parent.height else 0
                setPadding(32, 16, 32, 16)
                setTypeface(fonts[fontIndex()].second, if (karaoke && on) Typeface.BOLD else Typeface.NORMAL)
                setLineSpacing(0f, prefs.getFloat("spacing", 1f))
                setBackgroundColor(if (on && !focused() && !karaoke) soft else Color.TRANSPARENT)
                setTextColor(if (karaoke && on) green else ink)
                alpha = if (karaoke && !on) 0.35f else 1f
                // blank space: left half goes to the previous line, right half to the next
                setOnTouchListener { _, e -> x = e.x; y = e.y; false }
                setOnClickListener { if (!onWord(this, x, y)) { if (selLine >= 0) clearSelection() else step(if (x < width / 2) -1 else 1) } }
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
                if (player == null) browse()
                dialog.dismiss()
                toast("Saved “$w” at level $n")
            }.apply { setPadding(0, 0, 0, 0); setBackgroundColor(if (n < 5) levelColors[n - 1] else Color.LTGRAY); setTextColor(Color.BLACK) })
        }
        body.addView(row(*levels.toTypedArray()))
        body.addView(TextView(this).apply { text = listOf(portuguese(w), meaning).filter { it.isNotEmpty() }.joinToString("\n\n"); textSize = 16f; setPadding(0, 24, 0, 0) })
        dialog.show()
    }

    private fun fontDialog() {
        val body = column().apply { setPadding(48, 16, 48, 16) }
        val sample = TextView(this).apply { text = "The quick brown fox jumps over the lazy dog. This is how your lesson text will look."; setPadding(0, 0, 0, 32) }
        fun refresh() {
            sample.textSize = prefs.getInt("size", 18).toFloat()
            sample.typeface = fonts[fontIndex()].second
            sample.setLineSpacing(0f, prefs.getFloat("spacing", 1f))
            this@MainActivity.refresh()
        }
        fun size(step: Int) {
            prefs.edit().putInt("size", (prefs.getInt("size", 18) + step).coerceIn(12, 32)).apply(); refresh()
        }
        body.addView(sample)
        body.addView(row(button("A−") { size(-2) }, button("A+") { size(2) }))
        body.addView(row(*fonts.mapIndexed { i, f ->
            button(f.first) { prefs.edit().putInt("font", i).apply(); refresh() }
        }.toTypedArray()))
        body.addView(row(*listOf("Tight" to 1f, "Medium" to 1.3f, "Wide" to 1.6f).map { (name, value) ->
            button(name) { prefs.edit().putFloat("spacing", value).apply(); refresh() }
        }.toTypedArray()))
        refresh()
        AlertDialog.Builder(this).setTitle("Text settings").setView(body).setPositiveButton("Done", null).show()
    }

    private fun android.content.SharedPreferences.obj(name: String) = JSONObject(getString(name, "{}")!!)
    private fun put(name: String, k: String, v: JSONObject) =
        prefs.edit().putString(name, prefs.obj(name).put(k, v).toString()).apply()
    private fun savePosition() {
        player?.let { val done = it.currentPosition > it.duration - 2000
            put("pos", key, JSONObject().put("ms", if (done) 0 else it.currentPosition).put("dur", it.duration).put("done", done).put("at", System.currentTimeMillis())) }
    }
    private fun close() {
        tip?.dismiss(); tip = null; selLine = -1; savePosition(); handler.removeCallbacks(tick); player?.release(); player = null; playButton = null; seekBar = null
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
                2 -> {
                    val json = JSONObject().put("format", "lore-player").put("words", prefs.obj("words")).put("pos", prefs.obj("pos")).put("playlist", prefs.obj("playlist"))
                    contentResolver.openOutputStream(u, "wt")!!.use { it.write(json.toString().toByteArray()) }
                    toast("Backup saved")
                }
                3 -> {
                    val json = JSONObject(contentResolver.openInputStream(u)!!.bufferedReader().use { it.readText() })
                    require(json.optString("format") == "lore-player") { "not a Lore Player backup" }
                    // merge: for each word and lesson, the newer entry wins
                    for (name in listOf("words", "pos", "playlist")) {
                        val mine = prefs.obj(name)
                        val theirs = json.optJSONObject(name) ?: continue
                        for (k in theirs.keys()) {
                            val t = theirs.getJSONObject(k)
                            if (t.optLong("at") > (mine.optJSONObject(k)?.optLong("at") ?: 0L)) mine.put(k, t)
                        }
                        prefs.edit().putString(name, mine.toString()).apply()
                    }
                    saved = merged()
                    toast("Backup imported")
                }
            }
        } catch (e: Exception) { toast("Failed: ${e.message}") }
    }
}

class Under(val color: Int)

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
