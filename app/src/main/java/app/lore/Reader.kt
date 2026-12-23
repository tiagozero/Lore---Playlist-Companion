package app.lore

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ScrollView

// Reader theme: book pages with paper / sepia / dusk / night colours.
// y = the yellow of saved words for this theme, as 0xRRGGBB.
class RTheme(val key: String, val name: String, val bg: Int, val ink: Int, val mut: Int, val hl: Int,
             val ac: Int, val sheet: Int, val edge: Int, val y: Int)

// kind 0: saved word (filled), 1: new word (dotted underline), 2: phrase (solid underline)
class Mark(val start: Int, val end: Int, val kind: Int, val color: Int)

// kind 0: title, 1: byline, 2: first paragraph (no indent), 3: other paragraphs (indented)
class Para(val start: Int, val end: Int, val kind: Int)

class RTok(val start: Int, val end: Int, val space: Boolean, var x: Float = 0f, var w: Float = 0f)
class RLine(val start: Int, val vend: Int, val kind: Int, val top: Float, val h: Float, val base: Float,
            val hyphen: Boolean, val toks: List<RTok>)

// a sheet that never grows taller than 82% of the screen
class CappedScroll(context: Context) : ScrollView(context) {
    override fun onMeasure(w: Int, h: Int) {
        val cap = (MeasureSpec.getSize(h) * 0.82f).toInt()
        super.onMeasure(w, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
    }
}

// Draws the lesson as book pages (or one long scroll). Lines are broken by StaticLayout, then placed
// word by word here, so justification, highlights and taps all use the same positions.
class ReaderView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    var text = ""
    var paras: List<Para> = emptyList()
    private var face: Typeface = Typeface.SERIF
    private var boldFace: Typeface = Typeface.DEFAULT_BOLD
    private var sizePx = 60f
    private var spacing = 1.55f
    private var margin = 0f
    private var justify = true
    var paged = true
        private set
    private var ink = Color.BLACK
    private var muted = Color.GRAY
    private var hl = 0x26000000
    private val selColor = Color.parseColor("#1976D2")      // same blue as the other themes' selected words

    var scroller: ScrollView? = null
    var quick = false                                       // faster line breaking, for books
    var onWordTap: (Int) -> Boolean = { false }
    var onBlank: () -> Boolean = { false }
    var onCenter: () -> Unit = {}
    var onSlide: () -> Unit = {}                            // a sideways slide started something: close what is open
    var onEdge: (Int) -> Unit = {}                          // moved past the first (-1) or last (+1) page
    var onHold: (Int) -> Unit = {}
    var onProgress: (Float, String) -> Unit = { _, _ -> }

    private val body = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val titleP = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val byP = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    private var vw = 0
    private var vh = 0
    private var dirty = true
    private var built = false
    private var lines = ArrayList<RLine>()
    private var lineMarks: Array<ArrayList<Mark>> = emptyArray()
    private var marks: List<Mark> = emptyList()
    private var pageFirst = IntArray(1)
    private var pageTop = FloatArray(1)
    private var pageOfLine = IntArray(0)
    var pc = 1
        private set
    var page = 0
        private set
    private var contentH = 0
    var anchorOff = 0
    private var pendingReveal = -1
    private var curA = -1
    private var curB = -1
    private var selA = -1
    private var selB = -1

    private var animating = false
    private var animF = 1f
    private var animFrom = 0
    private var animDir = 1
    private var anim: ValueAnimator? = null

    private val topPad get() = dp(6f)

    fun style(face: Typeface, boldFace: Typeface, sizePx: Float, spacing: Float, margin: Float, justify: Boolean,
              paged: Boolean, ink: Int, muted: Int, hl: Int) {
        if (built) anchorOff = anchor()
        this.face = face; this.boldFace = boldFace; this.sizePx = sizePx; this.spacing = spacing
        this.margin = margin; this.justify = justify; this.paged = paged
        this.ink = ink; this.muted = muted; this.hl = hl
        dirty = true
        requestLayout(); invalidate()
    }

    fun setContent(text: String, paras: List<Para>) {
        this.text = text; this.paras = paras
        dirty = true; built = false
        scroller?.scrollTo(0, 0)
        requestLayout(); invalidate()
    }

    fun setViewport(w: Int, h: Int) {
        if (w == vw && h == vh) return
        if (built) anchorOff = anchor()
        vw = w; vh = h; dirty = true
        requestLayout(); invalidate()
    }

    fun setMarks(m: List<Mark>) { marks = m; buildLineMarks(); invalidate() }
    fun setActive(a: Int, b: Int) { curA = a; curB = b; invalidate() }
    fun setSelection(a: Int, b: Int) { selA = a; selB = b; invalidate() }

    // where the selection sits, in this view's own coordinates: the top of its first line and the bottom of its last
    fun selectionSpan(): IntArray? {
        if (!built || lines.isEmpty() || selA < 0 || selB <= selA) return null
        val a = lines[lineAt(selA)]
        val b = lines[lineAt(selB - 1)]
        val off = if (paged) pageTop[page.coerceIn(0, pc - 1)] else 0f
        return intArrayOf((a.top + topPad - off).toInt(), (b.top + b.h + topPad - off).toInt())
    }

    private fun paintOf(kind: Int): TextPaint = when (kind) { 0 -> titleP; 1 -> byP; else -> body }

    override fun onMeasure(ws: Int, hs: Int) {
        val w = if (vw > 0) vw else MeasureSpec.getSize(ws)
        if (dirty && vw > 0 && vh > 0) build()
        val h = if (paged) vh.coerceAtLeast(1) else maxOf(contentH, vh)
        setMeasuredDimension(w, h)
    }

    private fun build() {
        dirty = false
        body.typeface = face; body.textSize = sizePx; body.color = ink
        titleP.typeface = boldFace; titleP.textSize = sizePx * 1.5f; titleP.color = ink
        byP.typeface = face; byP.textSize = sizePx * 0.72f; byP.color = muted; byP.letterSpacing = 0.14f
        val cw = vw - 2 * margin
        val out = ArrayList<RLine>()
        lines = out
        if (cw < dp(60f) || vh <= 0) { built = false; return }
        var y = 0f
        for (p in paras) {
            if (p.end <= p.start) continue
            val paint = paintOf(p.kind)
            val size = paint.textSize
            val lh = if (p.kind == 0) size * 1.2f else size * spacing
            val mTop = if (p.kind == 0) size * 0.2f else 0f
            val mBot = when (p.kind) { 0 -> size * 0.1f; 1 -> size * 1.6f; else -> 0f }
            val indent = if (p.kind == 3) sizePx * 1.4f else 0f
            val sub = SpannableString(text.substring(p.start, p.end))
            if (indent > 0f) sub.setSpan(LeadingMarginSpan.Standard(indent.toInt(), 0), 0, sub.length, Spanned.SPAN_PARAGRAPH)
            val sl = StaticLayout.Builder.obtain(sub, 0, sub.length, paint, cw.toInt())
                .setBreakStrategy(if (quick) Layout.BREAK_STRATEGY_SIMPLE else Layout.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(if (p.kind >= 2) Layout.HYPHENATION_FREQUENCY_NORMAL else Layout.HYPHENATION_FREQUENCY_NONE)
                .setIncludePad(false).build()
            val asc = paint.ascent()
            val desc = paint.descent()
            val hw = paint.measureText("-")
            y += mTop
            for (l in 0 until sl.lineCount) {
                val ls = p.start + sl.getLineStart(l)
                val le = p.start + sl.getLineEnd(l)
                val ve = p.start + sl.getLineVisibleEnd(l)
                // a word cut in two by the line break gets a hyphen
                val hyph = p.kind >= 2 && ve == le && le < p.end && le > ls && text[le - 1].isLetter() && text[le].isLetter()
                val toks = ArrayList<RTok>()
                var i = ls
                while (i < ve) {
                    if (text[i] == ' ') { toks.add(RTok(i, i + 1, true)); i++ }
                    else { var j = i; while (j < ve && text[j] != ' ') j++; toks.add(RTok(i, j, false)); i = j }
                }
                val x0 = if (l == 0) indent else 0f
                val avail = cw - x0
                var natural = if (hyph) hw else 0f
                var spaces = 0
                for (t in toks) { t.w = paint.measureText(text, t.start, t.end); natural += t.w; if (t.space) spaces++ }
                val extra = if (justify && p.kind >= 2 && l < sl.lineCount - 1 && spaces > 0 && natural < avail) (avail - natural) / spaces else 0f
                var x = x0
                for (t in toks) { t.x = x; if (t.space) t.w += extra; x += t.w }
                val base = y + (lh - (desc - asc)) / 2f - asc
                out.add(RLine(ls, ve, p.kind, y, lh, base, hyph, toks))
                y += lh
            }
            y += mBot
        }
        // pages: as many whole lines as fit, the next line starts the next page
        val pf = ArrayList<Int>()
        val pt = ArrayList<Float>()
        pageOfLine = IntArray(out.size)
        if (paged) {
            val room = vh - topPad
            var top = 0f
            for (i in out.indices) {
                val ln = out[i]
                if (pf.isEmpty()) { pf.add(i); pt.add(0f); top = 0f }
                else if (ln.top + ln.h - top > room) { pf.add(i); pt.add(ln.top); top = ln.top }
                pageOfLine[i] = pf.size - 1
            }
        }
        if (pf.isEmpty()) { pf.add(0); pt.add(0f) }
        pageFirst = pf.toIntArray(); pageTop = pt.toFloatArray(); pc = pf.size
        contentH = Math.ceil((topPad + y + dp(30f)).toDouble()).toInt()
        built = true
        buildLineMarks()
        animating = false; anim?.cancel(); animF = 1f
        page = if (paged) pageOfOffset(anchorOff) else 0
        if (!paged) { val a = anchorOff; post { scroller?.scrollTo(0, scrollYFor(a)); report() } }
        if (pendingReveal >= 0) { val r = pendingReveal; pendingReveal = -1; reveal(r, true) }
        report()
    }

    private fun buildLineMarks() {
        val lm = Array(lines.size) { ArrayList<Mark>() }
        if (built) for (m in marks) {
            var i = lineAt(m.start)
            while (i < lines.size && lines[i].start < m.end) { lm[i].add(m); i++ }
        }
        lineMarks = lm
    }

    private fun lineAt(off: Int): Int {
        var lo = 0
        var hi = lines.size - 1
        var r = 0
        while (lo <= hi) {
            val m = (lo + hi) ushr 1
            if (lines[m].start <= off) { r = m; lo = m + 1 } else hi = m - 1
        }
        return r
    }

    private fun pageOfOffset(off: Int) = if (lines.isEmpty()) 0 else pageOfLine[lineAt(off)].coerceIn(0, pc - 1)
    private fun scrollYFor(off: Int) = if (lines.isEmpty()) 0 else (lines[lineAt(off)].top + topPad).toInt()

    // first character that is on screen now, kept when the text is laid out again
    fun anchor(): Int {
        if (!built || lines.isEmpty()) return anchorOff
        if (paged) return lines[pageFirst[page.coerceIn(0, pc - 1)].coerceIn(0, lines.size - 1)].start
        val y = (scroller?.scrollY ?: 0) - topPad
        val i = lines.indexOfFirst { it.top + it.h > y }
        return lines[if (i < 0) 0 else i].start
    }

    fun toStart() {
        anchorOff = 0
        if (!built) return
        if (paged) goTo(0, true) else scroller?.scrollTo(0, 0)
    }

    // bring this character on screen: its page, or (scrolling) a third of the way down
    fun reveal(off: Int, instant: Boolean) {
        if (!built) { pendingReveal = off; return }
        if (paged) { goTo(pageOfOffset(off), instant); return }
        val sv = scroller ?: return
        val ln = lines[lineAt(off)]
        val top = ln.top + topPad
        if (top < sv.scrollY || top + ln.h > sv.scrollY + sv.height - dp(40f)) {
            val to = (top - sv.height / 3f).toInt().coerceAtLeast(0)
            if (instant) sv.scrollTo(0, to) else sv.smoothScrollTo(0, to)
        }
    }

    fun turn(delta: Int) {
        if (paged && page + delta in 0 until pc) goTo(page + delta, false) else onEdge(delta)
    }

    fun goTo(n: Int, instant: Boolean) {
        if (!built) return
        val t = n.coerceIn(0, pc - 1)
        if (t == page && !animating) return
        anim?.cancel()
        if (instant || !isShown) { page = t; animating = false; animF = 1f; invalidate(); report(); return }
        animFrom = page
        animDir = if (t > page) 1 else -1
        page = t
        animating = true; animF = 0f
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 140
            interpolator = DecelerateInterpolator()
            addUpdateListener { animF = it.animatedValue as Float; invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) { animating = false; animF = 1f; invalidate() }
            })
            start()
        }
        report()
    }

    // posted: the footer is updated outside the measure pass
    private fun report() { post { reportNow() } }

    private fun reportNow() {
        if (!built) return
        if (paged) onProgress(if (pc > 1) page.toFloat() / (pc - 1) else 0f, "Page ${page + 1} of $pc")
        else {
            val max = (contentH - (scroller?.height ?: vh)).coerceAtLeast(1)
            onProgress(((scroller?.scrollY ?: 0).toFloat() / max).coerceIn(0f, 1f), "Scrolling")
        }
    }

    // Scroll layout draws only the lines near the screen (a screen above and below), not the whole chapter.
    // This is the part drawn last; it is drawn again when the screen gets close to its edge.
    private var drawnTop = 0
    private var drawnBottom = 0

    fun scrolled() {
        if (paged) return
        val sv = scroller ?: return
        val near = sv.height / 4
        if ((drawnTop > 0 && sv.scrollY - near < drawnTop) || (drawnBottom < contentH && sv.scrollY + sv.height + near > drawnBottom)) invalidate()
        report()
    }

    // ---- drawing
    override fun onDraw(c: Canvas) {
        if (!built || lines.isEmpty()) return
        if (!paged) {
            val screen = scroller?.height?.takeIf { it > 0 } ?: vh
            val y = scroller?.scrollY ?: 0
            drawnTop = maxOf(0, y - screen)
            drawnBottom = y + 2 * screen
            c.save()
            c.translate(margin, topPad)
            var lo = 0                                          // first line that reaches into that part
            var hi = lines.size
            while (lo < hi) { val m = (lo + hi) ushr 1; if (lines[m].top + lines[m].h + topPad < drawnTop) lo = m + 1 else hi = m }
            for (i in lo until lines.size) {
                if (lines[i].top + topPad > drawnBottom) break
                drawLine(c, i)
            }
            c.restore()
            return
        }
        if (animating) {
            drawPage(c, animFrom, -animDir * vw * animF)
            drawPage(c, page, animDir * vw * (1f - animF))
        } else drawPage(c, page, 0f)
    }

    private fun drawPage(c: Canvas, p: Int, dx: Float) {
        val a = pageFirst[p]
        val b = if (p + 1 < pc) pageFirst[p + 1] else lines.size
        c.save()
        c.clipRect(dx, 0f, dx + vw, vh.toFloat())
        c.translate(dx + margin, topPad - pageTop[p])
        for (i in a until b) drawLine(c, i)
        c.restore()
    }

    private fun xAt(ln: RLine, off: Int, p: TextPaint): Float {
        for (t in ln.toks) {
            if (off < t.end) return if (t.space || off <= t.start) t.x else t.x + p.measureText(text, t.start, off)
        }
        val last = ln.toks.lastOrNull() ?: return 0f
        return last.x + last.w
    }

    private fun seg(c: Canvas, ln: RLine, p: TextPaint, a: Int, b: Int, top: Float, bot: Float, color: Int, r: Float) {
        val s = maxOf(a, ln.start)
        val e = minOf(b, ln.vend)
        if (e <= s) return
        val x0 = xAt(ln, s, p)
        var x1 = xAt(ln, e, p)
        if (ln.hyphen && b >= ln.vend) x1 += p.measureText("-")
        fill.style = Paint.Style.FILL
        fill.color = color
        rect.set(x0, top, x1, bot)
        c.drawRoundRect(rect, r, r, fill)
    }

    private fun drawLine(c: Canvas, i: Int) {
        val ln = lines[i]
        val p = paintOf(ln.kind)
        val top = ln.base + p.ascent()
        val bot = ln.base + p.descent()
        if (ln.kind >= 2) {
            if (curB > curA && ln.vend > curA && ln.start < curB) seg(c, ln, p, curA, curB, top, bot, hl, dp(3f))
            for (m in lineMarks[i]) if (m.kind == 0) seg(c, ln, p, m.start, m.end, top, bot, m.color, dp(2f))
            if (selB > selA && ln.vend > selA && ln.start < selB) seg(c, ln, p, selA, selB, top, bot, selColor, dp(3f))
        }
        val keep = p.color
        for (t in ln.toks) {
            if (t.space) continue
            if (selB > selA && t.end > selA && t.start < selB && ln.kind >= 2) {
                val s = maxOf(selA, t.start)
                val e = minOf(selB, t.end)
                var x = t.x
                if (s > t.start) { c.drawText(text, t.start, s, x, ln.base, p); x += p.measureText(text, t.start, s) }
                p.color = Color.WHITE
                c.drawText(text, s, e, x, ln.base, p)
                x += p.measureText(text, s, e)
                p.color = keep
                if (e < t.end) c.drawText(text, e, t.end, x, ln.base, p)
            } else c.drawText(text, t.start, t.end, t.x, ln.base, p)
        }
        if (ln.hyphen) ln.toks.lastOrNull { !it.space }?.let { c.drawText("-", it.x + it.w, ln.base, p) }
        if (ln.kind >= 2) for (m in lineMarks[i]) {
            val s = maxOf(m.start, ln.start)
            val e = minOf(m.end, ln.vend)
            if (e <= s || m.kind == 0) continue
            val x0 = xAt(ln, s, p)
            var x1 = xAt(ln, e, p)
            if (ln.hyphen && m.end >= ln.vend) x1 += p.measureText("-")
            fill.color = m.color
            if (m.kind == 1) {
                // dotted underline: a new word
                val y = ln.base + dp(2.2f)
                val first = x0 + dp(0.75f)
                val count = Math.ceil(((x1 - first) / dp(2.6f)).toDouble()).toInt().coerceAtLeast(0)
                val points = FloatArray(count * 2) { if (it % 2 == 0) first + it / 2 * dp(2.6f) else y }
                fill.style = Paint.Style.STROKE
                fill.strokeWidth = dp(1.5f)
                fill.strokeCap = Paint.Cap.ROUND
                c.drawPoints(points, fill)
                fill.strokeCap = Paint.Cap.BUTT
                fill.style = Paint.Style.FILL
            } else {
                // solid underline: a phrase
                fill.style = Paint.Style.STROKE
                fill.strokeWidth = dp(2.5f)
                val y = ln.base + dp(5.5f)
                c.drawLine(x0, y, x1, y, fill)
                fill.style = Paint.Style.FILL
            }
        }
    }

    // ---- touch: a word opens the lookup; otherwise the left edge goes back, the right edge forward, the middle shows or hides the bars
    private fun hit(px: Float, py: Float, loose: Boolean): Int {
        if (!built) return -1
        val fx = px - margin
        val fy = if (paged) py - topPad + pageTop[page] else py - topPad
        val a = if (paged) pageFirst[page] else 0
        val b = if (paged && page + 1 < pc) pageFirst[page + 1] else lines.size
        for (i in a until b) {
            val ln = lines[i]
            if (fy < ln.top) return -1
            if (fy >= ln.top + ln.h) continue
            if (ln.kind < 2) return -1
            for (t in ln.toks) {
                if (t.space || fx < t.x - dp(3f) || fx > t.x + t.w + dp(3f)) continue
                var xx = t.x
                for (k in t.start until t.end) {
                    val w = body.measureText(text, k, k + 1)
                    if (fx < xx + w) return k
                    xx += w
                }
                return t.end - 1
            }
            return if (loose) ln.start else -1
        }
        return -1
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (!animating) {
                val off = hit(e.x, e.y, false)
                if (off >= 0 && onWordTap(off)) return true
            }
            if (onBlank()) return true
            if (paged) {
                val f = e.x / width
                if (f < 0.3f) turn(-1) else if (f > 0.7f) turn(1) else onCenter()
            } else onCenter()
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            val off = hit(e.x, e.y, true)
            if (off >= 0) onHold(off)
        }
    })

    private var downX = 0f
    private var downY = 0f
    private var sideways = false
    private var turned = false                              // this slide has already turned the page
    private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    private fun slide(dx: Float) {
        turned = true
        onSlide()
        turn(if (dx < 0) 1 else -1)                         // slide left: forward, like turning a page
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val dx = e.x - downX
        val dy = e.y - downY
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; sideways = false; turned = false }
            // once the finger clearly moves sideways, the scrolling page around this view must not take it over
            MotionEvent.ACTION_MOVE -> {
                if (!sideways && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) * 1.2f) {
                    sideways = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (sideways && !turned && Math.abs(dx) > dp(28f)) slide(dx)
            }
            // a short, quick flick counts too
            MotionEvent.ACTION_UP -> if (sideways && !turned && e.eventTime - e.downTime < 300) slide(dx)
        }
        return gestures.onTouchEvent(e)
    }
}
