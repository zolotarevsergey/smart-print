package uk.mwms1488.print

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.InputStream

/**
 * Друк PDF на Canon MF3010 напряму по USB: сторінки рендеряться в чорно-білий растр принтера
 * (4958×4677 точок, 600×400 dpi), пакуються у формат Canon ([CanonBdl]) і йдуть у принтер як є —
 * так само, як їх шле драйвер Canon з комп'ютера.
 */
object CanonPrint {
    private const val STRIP_BANDS = 4 // рендеримо по 1024 рядки: ціла сторінка в ARGB зайняла б 93 МБ

    fun print(ctx: Context, target: UsbPrinter.Target, pdf: InputStream, opts: UsbPrinter.Options) {
        val dir = File(ctx.cacheDir, "canon").apply { mkdirs() }
        val source = File.createTempFile("doc", ".pdf", dir)
        val job = File.createTempFile("job", ".bin", dir)
        try {
            source.outputStream().use { pdf.copyTo(it) }
            job.outputStream().buffered(64 * 1024).use { out -> build(source, opts.title, out) }
            UsbPrinter.transmit(ctx, target) { write ->
                val buf = ByteArray(16 * 1024)
                // копії драйвер Canon робить так само: повторює завдання цілком
                repeat(opts.copies.coerceIn(1, 99)) {
                    job.inputStream().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) write(buf, n)
                        }
                    }
                }
            }
        } finally {
            source.delete()
            job.delete()
        }
    }

    /** PDF → завдання Canon. Повертає кількість сторінок. */
    fun build(pdf: File, title: String, out: java.io.OutputStream): Int {
        val fd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try {
            PdfRenderer(fd)
        } catch (e: Exception) {
            fd.close()
            throw PrintException("Не вдалося прочитати PDF: ${e.message ?: e.javaClass.simpleName}")
        }
        try {
            val pages = renderer.pageCount
            if (pages == 0) throw PrintException("У документі немає сторінок")
            val w = CanonBdl.WIDTH
            val stripLines = STRIP_BANDS * CanonBdl.BAND_LINES
            val strip = Bitmap.createBitmap(w, stripLines, Bitmap.Config.ARGB_8888)
            val px = IntArray(w)
            var open: PdfRenderer.Page? = null
            var openIndex = -1
            try {
                CanonBdl.write(out, title, pages, { page, band, lines, rows ->
                    if (page != openIndex) {
                        open?.close()
                        open = renderer.openPage(page)
                        openIndex = page
                    }
                    val first = band % STRIP_BANDS == 0
                    if (first) {
                        strip.eraseColor(Color.WHITE)
                        open!!.render(strip, null, placement(open!!, band * CanonBdl.BAND_LINES), PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                    }
                    val top = (band % STRIP_BANDS) * CanonBdl.BAND_LINES
                    val y0 = band * CanonBdl.BAND_LINES
                    for (y in 0 until lines) {
                        strip.getPixels(px, 0, w, 0, top + y, w, 1)
                        pack(px, y0 + y, rows, y * CanonBdl.BYTES_PER_LINE)
                    }
                })
            } finally {
                open?.close()
                strip.recycle()
            }
            return pages
        } finally {
            renderer.close()
        }
    }

    /**
     * Сторінка PDF (пункти) → растр принтера. Аркуш у принтері завжди A4 книжкою: альбомна сторінка
     * повертається, сторінка іншого розміру вписується в A4 по центру. [fromLine] — верхній рядок смуги.
     */
    private fun placement(page: PdfRenderer.Page, fromLine: Int): Matrix {
        val a4w = 595.28f
        val a4h = 841.89f
        var pw = page.width.toFloat()
        var ph = page.height.toFloat()
        val m = Matrix()
        if (pw > ph) {
            m.postRotate(90f)
            m.postTranslate(ph, 0f)
            pw = ph.also { ph = pw }
        }
        // A4 з похибкою округлення друкуємо 1:1, решту вписуємо
        val s = if (kotlin.math.abs(pw - a4w) < 3 && kotlin.math.abs(ph - a4h) < 3) 1f else minOf(a4w / pw, a4h / ph)
        m.postScale(s, s)
        m.postTranslate((a4w - pw * s) / 2, (a4h - ph * s) / 2)
        m.postScale(CanonBdl.WIDTH / a4w, CanonBdl.HEIGHT / a4h)
        m.postTranslate(0f, -fromLine.toFloat())
        return m
    }

    // Півтони: растрова комірка 6×4 точки (при 600×400 dpi це квадрат 0,25 мм, ≈100 ліній на дюйм),
    // точка росте від центру. Майже чорне й майже біле друкуються суцільно — текст лишається чітким.
    private const val CELL_W = 6
    private const val CELL_H = 4
    private const val BLACK_BELOW = 56
    private const val WHITE_FROM = 208
    private val THRESHOLD: IntArray = run {
        val cells = (0 until CELL_W * CELL_H).sortedBy { i ->
            val dx = (i % CELL_W + 0.5 - CELL_W / 2.0) / 600.0
            val dy = (i / CELL_W + 0.5 - CELL_H / 2.0) / 400.0
            dx * dx + dy * dy + i * 1e-12
        }
        IntArray(CELL_W * CELL_H).also { t ->
            // центр комірки чорніє першим: йому найвищий поріг
            cells.forEachIndexed { rank, i ->
                t[i] = WHITE_FROM - ((rank + 0.5) * (WHITE_FROM - BLACK_BELOW) / cells.size).toInt()
            }
        }
    }

    private fun pack(px: IntArray, line: Int, rows: ByteArray, offset: Int) {
        val row = (line % CELL_H) * CELL_W
        var acc = 0
        var o = offset
        val w = px.size
        for (x in 0 until w) {
            val p = px[x]
            val black = if (p == -1) {
                false
            } else {
                val lum = (((p shr 16) and 0xff) * 77 + ((p shr 8) and 0xff) * 150 + (p and 0xff) * 29) shr 8
                lum < BLACK_BELOW || (lum < WHITE_FROM && lum < THRESHOLD[row + x % CELL_W])
            }
            acc = (acc shl 1) or (if (black) 1 else 0)
            if (x and 7 == 7) {
                rows[o++] = acc.toByte()
                acc = 0
            }
        }
        val rest = w and 7
        if (rest != 0) rows[o] = (acc shl (8 - rest)).toByte()
    }
}
