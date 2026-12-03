package uk.mwms1488.print

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt

/**
 * Word (.docx) → PDF просто на телефоні, щоб документ можна було надрукувати без Word.
 *
 * Це спрощена верстка: текст із жирним/курсивом/підкресленням, розміри й кольори шрифту, заголовки,
 * вирівнювання, списки, таблиці й малюнки в тексті. Колонтитули, виноски, плаваючі написи, колонки
 * й точне розбиття на сторінки не відтворюються — для «один в один» документ треба друкувати з Word
 * чи Google Документів через меню «Друк».
 */
object Docx {
    const val MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    const val MIME_OLD = "application/msword"

    fun isDocx(item: PrintItem.File) = item.mime == MIME || item.name.endsWith(".docx", ignoreCase = true)
    fun isOldDoc(item: PrintItem.File) =
        !isDocx(item) && (item.mime == MIME_OLD || item.name.endsWith(".doc", ignoreCase = true))

    private const val MAX_ENTRY = 40 * 1024 * 1024
    private const val A4_W = 595f
    private const val A4_H = 842f

    // ── модель ───────────────────────────────────────────────────────────────────────────

    private sealed class Block
    private class Para(
        val text: CharSequence,
        val align: Layout.Alignment,
        val justify: Boolean,
        val indent: Float,
        val before: Float,
    ) : Block()
    private class Pic(val bmp: Bitmap, val w: Float, val h: Float) : Block()
    private class Cell(val blocks: List<Block>, val span: Int)
    private class Table(val rows: List<List<Cell>>, val grid: List<Float>) : Block()
    private object PageBreak : Block()

    private data class Run(
        var bold: Boolean = false,
        var italic: Boolean = false,
        var underline: Boolean = false,
        var strike: Boolean = false,
        var caps: Boolean = false,
        var size: Float = 11f,
        var color: Int? = null,
        var font: String? = null,
    )

    private class Style {
        var basedOn: String? = null
        var bold: Boolean? = null
        var italic: Boolean? = null
        var size: Float? = null
        var color: Int? = null
        var font: String? = null
        var jc: String? = null
    }

    private class Ctx(
        val files: Map<String, ByteArray>,
        val styles: Map<String, Style>,
        val defaultStyle: String?,
        val base: Run,
        val rels: Map<String, String>,
        /** numId → рівень → формат («bullet», «decimal»…). */
        val numbering: Map<String, Map<Int, String>>,
    ) {
        val counters = HashMap<String, IntArray>()
        var landscape = false
        var margins = floatArrayOf(57f, 57f, 57f, 57f) // ліве, верхнє, праве, нижнє

        fun style(id: String?): Pair<Run, String?> {
            val chain = ArrayList<Style>()
            var cur = (id ?: defaultStyle)?.let { styles[it] }
            while (cur != null && chain.size < 12) {
                chain += cur
                cur = cur.basedOn?.let { styles[it] }
            }
            val run = base.copy()
            var jc: String? = null
            for (s in chain.asReversed()) {
                s.bold?.let { run.bold = it }
                s.italic?.let { run.italic = it }
                s.size?.let { run.size = it }
                s.color?.let { run.color = it }
                s.font?.let { run.font = it }
                s.jc?.let { jc = it }
            }
            return run to jc
        }

        fun marker(numId: String, level: Int): String {
            val fmt = numbering[numId]?.get(level) ?: "bullet"
            val c = counters.getOrPut(numId) { IntArray(10) }
            val l = level.coerceIn(0, 9)
            c[l]++
            for (i in l + 1..9) c[i] = 0
            val n = c[l]
            return when (fmt) {
                "bullet", "none" -> if (l % 2 == 0) "•" else "◦"
                "lowerLetter" -> "${'a' + (n - 1) % 26})"
                "upperLetter" -> "${'A' + (n - 1) % 26})"
                else -> "$n."
            }
        }

        fun image(rid: String): Bitmap? {
            val target = rels[rid] ?: return null
            val bytes = files["word/" + target.removePrefix("/word/").removePrefix("./")] ?: return null
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            if (o.outWidth <= 0) return null // EMF/WMF тощо
            var sample = 1
            while (maxOf(o.outWidth, o.outHeight) / sample > 2400) sample *= 2
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }

    // ── вхід ─────────────────────────────────────────────────────────────────────────────

    fun toPdf(ctx: Context, item: PrintItem.File): UsbDocs.Doc {
        val files = HashMap<String, ByteArray>()
        try {
            (ctx.contentResolver.openInputStream(item.uri) ?: throw PrintException("Не вдалося відкрити файл")).use { raw ->
                ZipInputStream(raw.buffered()).use { zip ->
                    while (true) {
                        val e = zip.nextEntry ?: break
                        val name = e.name
                        val wanted = name == "word/document.xml" || name == "word/styles.xml" || name == "word/numbering.xml" ||
                            name == "word/_rels/document.xml.rels" || name.startsWith("word/media/")
                        if (!wanted || e.isDirectory) continue
                        val bytes = zip.readBytes()
                        if (bytes.size <= MAX_ENTRY) files[name] = bytes
                    }
                }
            }
        } catch (e: PrintException) {
            throw e
        } catch (e: Exception) {
            throw PrintException("Не вдалося прочитати документ Word: ${e.message ?: e.javaClass.simpleName}")
        }
        val body = files["word/document.xml"]
            ?: throw PrintException("Це не документ Word (.docx) або він захищений паролем")

        val styles = HashMap<String, Style>()
        val base = Run()
        var defaultStyle: String? = null
        files["word/styles.xml"]?.let { defaultStyle = readStyles(it, styles, base) }
        val c = Ctx(files, styles, defaultStyle, base, readRels(files["word/_rels/document.xml.rels"]), readNumbering(files["word/numbering.xml"]))

        val blocks = ArrayList<Block>()
        val p = parser(body)
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) break
            if (ev != XmlPullParser.START_TAG) continue
            when (p.name) {
                "w:p" -> blocks += para(p, c)
                "w:tbl" -> blocks += table(p, c)
                "w:sectPr" -> section(p, c)
            }
        }
        return render(blocks, c)
    }

    private fun parser(bytes: ByteArray): XmlPullParser =
        XmlPullParserFactory.newInstance().newPullParser().apply { setInput(ByteArrayInputStream(bytes), null) }

    private fun XmlPullParser.attr(name: String): String? {
        for (i in 0 until attributeCount) if (getAttributeName(i) == name) return getAttributeValue(i)
        return null
    }

    private fun XmlPullParser.skip() {
        var depth = 1
        while (depth > 0) when (next()) {
            XmlPullParser.START_TAG -> depth++
            XmlPullParser.END_TAG -> depth--
            XmlPullParser.END_DOCUMENT -> return
        }
    }

    /** `<w:b/>` — увімкнено, `<w:b w:val="0"/>` — вимкнено. */
    private fun XmlPullParser.on(): Boolean = attr("w:val").let { it == null || (it != "0" && it != "false" && it != "none") }

    private fun color(hex: String?): Int? =
        if (hex == null || hex == "auto" || hex.length != 6) null else runCatching { Color.parseColor("#$hex") }.getOrNull()

    private fun family(font: String?): String? = when {
        font == null -> null
        font.contains("Courier", true) || font.contains("Consolas", true) || font.contains("Mono", true) -> "monospace"
        font.contains("Times", true) || font.contains("Cambria", true) || font.contains("Georgia", true) ||
            font.contains("Garamond", true) || font.contains("Serif", true) && !font.contains("Sans", true) -> "serif"
        else -> "sans-serif"
    }

    // ── styles.xml, numbering.xml, rels ──────────────────────────────────────────────────

    /** Повертає id стилю абзацу за замовчуванням; [base] заповнює типовим шрифтом документа. */
    private fun readStyles(bytes: ByteArray, out: MutableMap<String, Style>, base: Run): String? {
        var default: String? = null
        runCatching {
            val p = parser(bytes)
            var cur: Style? = null
            var inDefaults = false
            var inTablePart = false // оформлення окремих рядків таблиці — не властивості самого стилю
            while (true) {
                val ev = p.next()
                if (ev == XmlPullParser.END_DOCUMENT) break
                if (ev == XmlPullParser.END_TAG) {
                    when (p.name) {
                        "w:style" -> cur = null
                        "w:docDefaults" -> inDefaults = false
                        "w:tblStylePr" -> inTablePart = false
                    }
                    continue
                }
                if (ev != XmlPullParser.START_TAG) continue
                val t = cur
                when (p.name) {
                    "w:docDefaults" -> inDefaults = true
                    "w:tblStylePr" -> inTablePart = true
                    "w:style" -> {
                        val id = p.attr("w:styleId")
                        cur = if (id == null) null else Style().also { out[id] = it }
                        if (id != null && p.attr("w:type") == "paragraph" && p.attr("w:default") == "1") default = id
                    }
                    "w:basedOn" -> t?.basedOn = p.attr("w:val")
                    "w:b" -> if (inDefaults) base.bold = p.on() else if (!inTablePart) t?.bold = p.on()
                    "w:i" -> if (inDefaults) base.italic = p.on() else if (!inTablePart) t?.italic = p.on()
                    "w:sz" -> p.attr("w:val")?.toFloatOrNull()?.let {
                        if (inDefaults) base.size = it / 2 else if (!inTablePart) t?.size = it / 2
                    }
                    "w:color" -> color(p.attr("w:val"))?.let { if (!inDefaults && !inTablePart) t?.color = it }
                    "w:rFonts" -> family(p.attr("w:ascii") ?: p.attr("w:hAnsi") ?: p.attr("w:cs"))?.let {
                        if (inDefaults) base.font = it else if (!inTablePart) t?.font = it
                    }
                    "w:jc" -> if (!inDefaults && !inTablePart) t?.jc = p.attr("w:val")
                }
            }
        }
        return default
    }

    private fun readRels(bytes: ByteArray?): Map<String, String> {
        val map = HashMap<String, String>()
        if (bytes == null) return map
        runCatching {
            val p = parser(bytes)
            while (true) {
                val ev = p.next()
                if (ev == XmlPullParser.END_DOCUMENT) break
                if (ev == XmlPullParser.START_TAG && p.name == "Relationship") {
                    val id = p.attr("Id")
                    val target = p.attr("Target")
                    if (id != null && target != null && p.attr("TargetMode") != "External") map[id] = target
                }
            }
        }
        return map
    }

    private fun readNumbering(bytes: ByteArray?): Map<String, Map<Int, String>> {
        val result = HashMap<String, Map<Int, String>>()
        if (bytes == null) return result
        runCatching {
            val abstracts = HashMap<String, HashMap<Int, String>>()
            val p = parser(bytes)
            var abs: HashMap<Int, String>? = null
            var level = 0
            var num: String? = null
            while (true) {
                val ev = p.next()
                if (ev == XmlPullParser.END_DOCUMENT) break
                if (ev == XmlPullParser.END_TAG) {
                    if (p.name == "w:abstractNum") abs = null
                    if (p.name == "w:num") num = null
                    continue
                }
                if (ev != XmlPullParser.START_TAG) continue
                when (p.name) {
                    "w:abstractNum" -> abs = HashMap<Int, String>().also { abstracts[p.attr("w:abstractNumId").orEmpty()] = it }
                    "w:lvl" -> level = p.attr("w:ilvl")?.toIntOrNull() ?: 0
                    "w:numFmt" -> abs?.put(level, p.attr("w:val") ?: "decimal")
                    "w:num" -> num = p.attr("w:numId")
                    "w:abstractNumId" -> num?.let { n -> abstracts[p.attr("w:val").orEmpty()]?.let { result[n] = it } }
                }
            }
        }
        return result
    }

    private fun section(p: XmlPullParser, c: Ctx) {
        val depth = p.depth
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT || (ev == XmlPullParser.END_TAG && p.depth == depth)) break
            if (ev != XmlPullParser.START_TAG) continue
            fun pt(name: String) = p.attr(name)?.toFloatOrNull()?.div(20f)
            when (p.name) {
                "w:pgSz" -> {
                    val w = pt("w:w")
                    val h = pt("w:h")
                    c.landscape = p.attr("w:orient") == "landscape" || (w != null && h != null && w > h)
                }
                "w:pgMar" -> c.margins = floatArrayOf(
                    (pt("w:left") ?: 57f).coerceIn(20f, 110f), (pt("w:top") ?: 57f).coerceIn(20f, 110f),
                    (pt("w:right") ?: 57f).coerceIn(20f, 110f), (pt("w:bottom") ?: 57f).coerceIn(20f, 110f),
                )
            }
        }
    }

    // ── document.xml ─────────────────────────────────────────────────────────────────────

    private fun para(p: XmlPullParser, c: Ctx): List<Block> {
        val depth = p.depth
        val out = ArrayList<Block>()
        val nested = ArrayList<Block>()
        val sb = SpannableStringBuilder()
        var styleId: String? = null
        var jc: String? = null
        var numId: String? = null
        var level = 0
        var inPPr = false
        var resolved: Pair<Run, String?>? = null
        var run: Run? = null
        var first = true
        var extentW = 0f
        var extentH = 0f

        fun base(): Pair<Run, String?> = resolved ?: c.style(styleId).also { resolved = it }

        fun emit() {
            val (r, styleJc) = base()
            val text = SpannableStringBuilder(sb)
            sb.clear()
            var indent = 0f
            if (first && numId != null && numId != "0") {
                val mark = c.marker(numId!!, level) + "  "
                text.insert(0, mark)
                text.setSpan(AbsoluteSizeSpan(r.size.roundToInt()), 0, mark.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                r.font?.let { text.setSpan(TypefaceSpan(it), 0, mark.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                indent = 18f * (level + 1)
            }
            if (text.isEmpty()) {
                // порожній абзац — порожній рядок висотою шрифту абзацу
                text.append(" ")
                text.setSpan(AbsoluteSizeSpan(r.size.roundToInt()), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val a = jc ?: styleJc
            val align = when (a) {
                "center" -> Layout.Alignment.ALIGN_CENTER
                "right", "end" -> Layout.Alignment.ALIGN_OPPOSITE
                else -> Layout.Alignment.ALIGN_NORMAL
            }
            val heading = r.size >= c.base.size + 2 && r.bold
            out += Para(text, align, a == "both" || a == "distribute", indent, if (first && heading) 8f else 0f)
            first = false
        }

        fun append(s: String) {
            if (s.isEmpty()) return
            val r = run ?: base().first
            val start = sb.length
            sb.append(if (r.caps) s.uppercase() else s)
            val end = sb.length
            val flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            sb.setSpan(AbsoluteSizeSpan(r.size.roundToInt().coerceIn(4, 96)), start, end, flags)
            val style = (if (r.bold) android.graphics.Typeface.BOLD else 0) or (if (r.italic) android.graphics.Typeface.ITALIC else 0)
            if (style != 0) sb.setSpan(StyleSpan(style), start, end, flags)
            if (r.underline) sb.setSpan(UnderlineSpan(), start, end, flags)
            if (r.strike) sb.setSpan(StrikethroughSpan(), start, end, flags)
            r.color?.let { sb.setSpan(ForegroundColorSpan(it), start, end, flags) }
            r.font?.let { sb.setSpan(TypefaceSpan(it), start, end, flags) }
        }

        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) break
            if (ev == XmlPullParser.END_TAG) {
                if (p.depth == depth) break
                when (p.name) {
                    "w:pPr" -> inPPr = false
                    "w:r" -> run = null
                }
                continue
            }
            if (ev != XmlPullParser.START_TAG) continue
            val r = run
            when (p.name) {
                "w:pPr" -> inPPr = true
                "w:pStyle" -> if (inPPr) styleId = p.attr("w:val")
                "w:jc" -> if (inPPr) jc = p.attr("w:val")
                "w:numId" -> if (inPPr) numId = p.attr("w:val")
                "w:ilvl" -> if (inPPr) level = p.attr("w:val")?.toIntOrNull() ?: 0
                "w:pageBreakBefore" -> if (inPPr && p.on()) out += PageBreak
                "w:rPr" -> if (inPPr) p.skip() // властивості знака абзацу, не тексту
                "w:r" -> run = base().first.copy()
                "w:b" -> r?.bold = p.on()
                "w:i" -> r?.italic = p.on()
                "w:u" -> r?.underline = p.on()
                "w:strike" -> r?.strike = p.on()
                "w:caps" -> r?.caps = p.on()
                "w:sz" -> p.attr("w:val")?.toFloatOrNull()?.let { r?.size = it / 2 }
                "w:color" -> color(p.attr("w:val"))?.let { r?.color = it }
                "w:rFonts" -> family(p.attr("w:ascii") ?: p.attr("w:hAnsi") ?: p.attr("w:cs"))?.let { r?.font = it }
                "w:t" -> append(p.nextText())
                "w:tab" -> if (!inPPr) append("    ")
                "w:cr" -> append("\n")
                "w:noBreakHyphen" -> append("-")
                "w:br" -> if (p.attr("w:type") == "page") {
                    emit()
                    out += PageBreak
                } else {
                    append("\n")
                }
                "wp:extent" -> {
                    extentW = (p.attr("cx")?.toFloatOrNull() ?: 0f) / 12700f
                    extentH = (p.attr("cy")?.toFloatOrNull() ?: 0f) / 12700f
                }
                "a:blip" -> (p.attr("r:embed") ?: p.attr("r:link"))?.let { c.image(it) }?.let { bmp ->
                    if (sb.isNotEmpty()) emit()
                    first = false
                    val w = if (extentW > 1f) extentW else bmp.width * 0.75f
                    val h = if (extentH > 1f) extentH else bmp.height * 0.75f
                    out += Pic(bmp, w, h)
                }
                "w:p" -> nested += para(p, c) // текст у написі (text box)
                "w:tbl" -> nested += table(p, c)
                "mc:Fallback", "w:del", "w:moveFrom", "w:pPrChange", "w:rPrChange", "w:instrText", "w:delText" -> p.skip()
            }
        }
        if (sb.isNotEmpty() || out.none { it is Para || it is Pic }) emit()
        return out + nested
    }

    private fun table(p: XmlPullParser, c: Ctx): Table {
        val depth = p.depth
        val rows = ArrayList<List<Cell>>()
        val grid = ArrayList<Float>()
        var row: ArrayList<Cell>? = null
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) break
            if (ev == XmlPullParser.END_TAG) {
                if (p.depth == depth) break
                if (p.name == "w:tr") row?.let { if (it.isNotEmpty()) rows += it }
                continue
            }
            if (ev != XmlPullParser.START_TAG) continue
            when (p.name) {
                "w:gridCol" -> p.attr("w:w")?.toFloatOrNull()?.let { grid += it }
                "w:tr" -> row = ArrayList()
                "w:tc" -> row?.add(cell(p, c))
            }
        }
        return Table(rows, grid)
    }

    private fun cell(p: XmlPullParser, c: Ctx): Cell {
        val depth = p.depth
        val blocks = ArrayList<Block>()
        var span = 1
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT || (ev == XmlPullParser.END_TAG && p.depth == depth)) break
            if (ev != XmlPullParser.START_TAG) continue
            when (p.name) {
                "w:gridSpan" -> span = p.attr("w:val")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                "w:p" -> blocks += para(p, c)
                // вкладена таблиця — її клітинки йдуть підряд абзацами
                "w:tbl" -> table(p, c).rows.forEach { r -> r.forEach { blocks += it.blocks } }
            }
        }
        return Cell(blocks, span)
    }

    // ── верстка в PDF ────────────────────────────────────────────────────────────────────

    private fun render(blocks: List<Block>, c: Ctx): UsbDocs.Doc {
        val pageW = if (c.landscape) A4_H else A4_W
        val pageH = if (c.landscape) A4_W else A4_H
        val left = c.margins[0]
        val top = c.margins[1]
        val width = pageW - left - c.margins[2]
        val bottom = pageH - c.margins[3]
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = c.base.size
        }
        val line = Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.5f
            color = Color.BLACK
        }
        val pdf = PdfDocument()
        var pages = 0
        var page: PdfDocument.Page? = null
        var y = top

        fun canvas(): Canvas {
            val cur = page ?: pdf.startPage(PdfDocument.PageInfo.Builder(pageW.toInt(), pageH.toInt(), ++pages).create()).also {
                page = it
                y = top
            }
            return cur.canvas
        }

        fun newPage() {
            page?.let { pdf.finishPage(it) }
            page = null
            canvas()
        }

        fun layout(par: Para, w: Float): StaticLayout =
            StaticLayout.Builder.obtain(par.text, 0, par.text.length, paint, w.toInt().coerceAtLeast(20))
                .setAlignment(par.align)
                .setLineSpacing(0f, 1.12f)
                .setJustificationMode(if (par.justify) Layout.JUSTIFICATION_MODE_INTER_WORD else Layout.JUSTIFICATION_MODE_NONE)
                .build()

        /** Абзац тече зі сторінки на сторінку цілими рядками. */
        fun drawPara(par: Para, x: Float, w: Float) {
            val l = layout(par, w - par.indent)
            canvas()
            if (y > top) y += par.before
            var from = 0
            while (from < l.lineCount) {
                val startTop = l.getLineTop(from)
                var to = from
                while (to < l.lineCount && y + (l.getLineBottom(to) - startTop) <= bottom) to++
                if (to == from) {
                    if (y > top) {
                        newPage()
                        continue
                    }
                    to = from + 1 // рядок, вищий за сторінку
                }
                val endBottom = l.getLineBottom(to - 1)
                val cv = canvas()
                cv.save()
                cv.translate(x + par.indent, y - startTop)
                cv.clipRect(0f, startTop.toFloat(), w, endBottom.toFloat())
                l.draw(cv)
                cv.restore()
                y += endBottom - startTop
                from = to
                if (from < l.lineCount) newPage()
            }
            y += 5f
        }

        fun drawPic(pic: Pic, x: Float, w: Float) {
            val scale = minOf(1f, w / pic.w, (bottom - top) / pic.h)
            val pw = pic.w * scale
            val ph = pic.h * scale
            canvas()
            if (y + ph > bottom && y > top) newPage()
            canvas().drawBitmap(pic.bmp, null, RectF(x, y, x + pw, y + ph), Paint(Paint.FILTER_BITMAP_FLAG))
            y += ph + 5f
        }

        fun drawTable(t: Table) {
            val cols = maxOf(t.grid.size, t.rows.maxOfOrNull { r -> r.sumOf { it.span } } ?: 0)
            if (cols == 0) return
            val weights = FloatArray(cols) { t.grid.getOrNull(it)?.takeIf { g -> g > 0 } ?: 1f }
            if (t.grid.size < cols) weights.fill(1f)
            val total = weights.sum()
            val pad = 3f
            for (row in t.rows) {
                // ширини клітинок з урахуванням об'єднань
                var col = 0
                val xs = ArrayList<Float>()
                val ws = ArrayList<Float>()
                var x = left
                for (cell in row) {
                    var w = 0f
                    for (i in col until minOf(cols, col + cell.span)) w += weights[i] / total * width
                    if (w <= 0f) w = width / cols
                    xs += x
                    ws += w
                    x += w
                    col += cell.span
                }
                val layouts = row.mapIndexed { i, cell ->
                    cell.blocks.filterIsInstance<Para>().map { it to layout(it, ws[i] - 2 * pad - it.indent) }
                }
                val h = (layouts.maxOfOrNull { ls -> ls.sumOf { it.second.height } } ?: 0) + 2 * pad
                canvas()
                if (y + h > bottom && y > top) newPage()
                val cv = canvas()
                row.forEachIndexed { i, _ ->
                    var cy = y + pad
                    cv.save()
                    cv.clipRect(xs[i], y, xs[i] + ws[i], minOf(y + h, bottom))
                    for ((par, l) in layouts[i]) {
                        cv.save()
                        cv.translate(xs[i] + pad + par.indent, cy)
                        l.draw(cv)
                        cv.restore()
                        cy += l.height
                    }
                    cv.restore()
                    cv.drawRect(xs[i], y, xs[i] + ws[i], minOf(y + h, bottom), line)
                }
                y = minOf(y + h, bottom)
            }
            y += 6f
        }

        for (b in blocks) when (b) {
            is Para -> drawPara(b, left, width)
            is Pic -> drawPic(b, left, width)
            is Table -> drawTable(b)
            PageBreak -> if (page != null && y > top) newPage()
        }
        canvas() // порожній документ — один чистий аркуш
        page?.let { pdf.finishPage(it) }
        return UsbDocs.finish(pdf, pages)
    }
}
