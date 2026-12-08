package uk.mwms1488.print

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.Calendar
import java.util.TimeZone

/**
 * Завдання друку для Canon MF3010 у його власному форматі (UFR II LT, у драйвері Canon — «BDL»),
 * щоб друкувати на нього напряму, без комп'ютера з драйвером.
 *
 * Формат відновлено з виходу драйвера Canon для macOS (фільтр `capdftopdl`): завдання — це низка
 * пакетів із 20-байтним заголовком `CD CA …`, сторінка — чорно-білий растр 4958×4677 точок
 * (600 dpi по ширині, 400 dpi по висоті, A4 цілком), порізаний на смуги по 256 рядків і стиснутий
 * стандартним JBIG (ITU-T T.82: один шар, дворядковий шаблон, типове передбачення, смужки по
 * 128 рядків зі скиданням стану після кожної смуги).
 *
 * Тест `CanonBdlTest` бере растр, розкодований із завдань справжнього драйвера, і перевіряє, що цей
 * код видає ті самі байти. Лише A4: для інших форматів драйвер міняє роздільність і розмітку.
 *
 * Клас не залежить від Android — растр сторінок дає той, хто викликає.
 */
object CanonBdl {
    /** Растр сторінки A4: ширина й висота в точках, байтів на рядок (старший біт — ліва точка, 1 = чорне). */
    const val WIDTH = 4958
    const val HEIGHT = 4677
    const val BYTES_PER_LINE = (WIDTH + 7) / 8
    const val BAND_LINES = 256
    val BANDS = (HEIGHT + BAND_LINES - 1) / BAND_LINES

    private const val STRIPE_LINES = 128
    private const val PACKET_DATA = 4075 // драйвер ріже потік команд на пакети по 4096 байтів

    /** Заповнює [rows] рядками смуги [band] сторінки [page] (обидва з нуля); рядків у смузі — [lines]. */
    fun interface Raster {
        fun band(page: Int, band: Int, lines: Int, rows: ByteArray)
    }

    fun linesIn(band: Int): Int = minOf(BAND_LINES, HEIGHT - band * BAND_LINES)

    /**
     * Пише одне завдання (усі сторінки, один примірник) і повертає його довжину.
     * Копії драйвер Canon робить так само — повторює завдання цілком.
     */
    fun write(
        out: OutputStream,
        title: String,
        pages: Int,
        raster: Raster,
        host: String = "SmartPrint",
        time: ByteArray = timestamp(),
    ): Long {
        val w = Counting(out)
        val name = asciiName(title)

        // ── заголовок завдання
        val head = ByteArrayOutputStream()
        head.u16(8) // кількість полів
        head.field(0x00f0, byteArrayOf(1))
        head.field(0x0130, byteArrayOf(3, 0, 0))
        head.field(0x0004, name)
        head.field(0x0117, name)
        head.field(0x000d, byteArrayOf(4))
        head.field(0x0118, JOB_ID + ByteArray(16) + fixed(host, 16) + fixed(host, 16))
        head.field(0x000c, byteArrayOf(0x32))
        head.field(0x0009, time)
        w.packet(0x6b, 0, head.toByteArray())

        w.packet(0x12, 0, hex("07d70001"))
        w.packet(0x14, 0, hex("00000000"))
        w.packet(0x15, 0, hex("08b302"))
        w.packet(0x15, 0, hex("082b") + name)
        for (p in listOf("07d70001", "07d80f", "07d91700000000", "084a04", "07da00", "08a5fefefffe000000000000000003")) {
            w.packet(0x15, 0, hex(p))
        }
        w.packet(0x17, 0, hex("00000000"))
        // 07ed…0002… — папір A4; 003a 08 0258 0190 — 600×400 dpi
        for (p in listOf(
            "002e830000", "08b502", "086e010b0000", "07ed03fe0002000000000000000003", "07d70001", "07df01", "07e004",
            "07e100000000", "003a0802580190", "097200", "097101",
        )) {
            w.packet(0x18, 0, hex(p))
        }

        // ── сторінки
        val rows = ByteArray(BAND_LINES * BYTES_PER_LINE)
        val jbig = Jbig()
        val pageSize = hex("e785135e1b68de8000c800caa10000cb00") // 4958×7016 — A4 у точках 600 dpi
        for (page in 0 until pages) {
            if (page == 0) {
                w.ops(hex("01c18510001084c200d8840258dd80c8f0840800e984019002c300c500c60051f20003") + pageSize)
            } else {
                w.ops(hex("03") + pageSize)
            }
            for (band in 0 until BANDS) {
                val lines = linesIn(band)
                java.util.Arrays.fill(rows, 0, lines * BYTES_PER_LINE, 0)
                raster.band(page, band, lines, rows)
                val data = ByteArrayOutputStream()
                if (band == 0) data.write(BIH)
                jbig.encodeBand(rows, lines, data)

                val op = ByteArrayOutputStream()
                if (band == 0) op.write(hex("61e68001e500"))
                op.write(0x62)
                op.write(0xe3); op.write(0x85); op.u16(WIDTH); op.u16(lines)
                if (band == 0) op.write(hex("e8a10000")) else op.write(byteArrayOf(0xe8.toByte(), 0xa5.toByte(), 0, 0, band.toByte(), 0))
                op.write(hex("e105"))
                op.write(0xd7)
                val n = data.size()
                when {
                    n < 0x100 -> { op.write(0xa0); op.write(n); op.write(0x9c); op.write(n) }
                    n < 0x10000 -> { op.write(0xa4); op.u16(n); op.write(0x9d); op.u16(n) }
                    else -> { op.write(0xa8); op.u32(n); op.write(0x9e); op.u32(n) }
                }
                data.writeTo(op)
                w.ops(op.toByteArray())
            }
            w.ops(hex("13"))
        }
        w.ops(hex("1211"))
        w.packet(0x1a, 0, byteArrayOf(1))

        // ── кінець завдання
        val count = ByteArrayOutputStream().apply { u16(0x0113); u32(pages) }.toByteArray()
        w.packet(0x19, 0, ByteArray(0))
        w.packet(0x15, 0, count)
        w.packet(0x16, 0, ByteArray(0))
        w.packet(0x12, 0, count)
        // довжина всього завдання разом із цим і останнім пакетом
        val total = w.count + (20 + 6) + (20 + 1)
        w.packet(0x12, 0, ByteArrayOutputStream().apply { u16(0x07d6); u32(total.toInt()) }.toByteArray())
        w.packet(0x13, 0, byteArrayOf(0))
        return w.count
    }

    /** Дата й час у форматі заголовка: рік·12 біт + місяць·4, день·5 біт + день тижня·3, 0, година, хвилина, мілісекунди хвилини. */
    fun timestamp(millis: Long = System.currentTimeMillis()): ByteArray {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = millis }
        val ym = (c.get(Calendar.YEAR) shl 4) or (c.get(Calendar.MONTH) + 1)
        val dow = c.get(Calendar.DAY_OF_WEEK) - 1 // неділя = 0
        val ms = c.get(Calendar.SECOND) * 1000 + c.get(Calendar.MILLISECOND)
        return byteArrayOf(
            (ym shr 8).toByte(), ym.toByte(), ((c.get(Calendar.DAY_OF_MONTH) shl 3) or dow).toByte(), 0,
            c.get(Calendar.HOUR_OF_DAY).toByte(), c.get(Calendar.MINUTE).toByte(), (ms shr 8).toByte(), ms.toByte(),
        )
    }

    // 16 байтів із заголовка драйвера: у всіх його завданнях однакові
    private val JOB_ID = hex("8bf23a272e1e44d4b21f573297d793ab")

    /** Заголовок JBIG (BIH): один шар, 4958×4677, смужки по 128 рядків, LRLTWO + TPBON. */
    private val BIH = hex("0000010000" + "00135e" + "00001245" + "00000080" + "00000048")

    /** Назва документа: `00 04`, довжина, текст. Принтер показує її латиницею, решту міняємо на «_». */
    private fun asciiName(title: String): ByteArray {
        val s = title.map { if (it in ' '..'~') it else '_' }.joinToString("").trim().take(60).ifEmpty { "Android" }
        return byteArrayOf(0, 4, s.length.toByte()) + s.toByteArray(Charsets.US_ASCII)
    }

    private fun fixed(s: String, size: Int): ByteArray =
        s.filter { it in ' '..'~' }.take(size - 1).toByteArray(Charsets.US_ASCII).copyOf(size)

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun ByteArrayOutputStream.u16(v: Int) { write(v shr 8); write(v) }
    private fun ByteArrayOutputStream.u32(v: Int) { write(v ushr 24); write(v shr 16); write(v shr 8); write(v) }
    private fun ByteArrayOutputStream.field(tag: Int, value: ByteArray) { u16(tag); u16(value.size); write(value) }

    private class Counting(private val out: OutputStream) {
        var count = 0L

        fun packet(type: Int, flag: Int, payload: ByteArray, offset: Int = 0, length: Int = payload.size, lead: Boolean = false) {
            val n = length + if (lead) 1 else 0
            val h = ByteArray(20)
            h[0] = 0xcd.toByte(); h[1] = 0xca.toByte(); h[2] = 0x10; h[3] = flag.toByte()
            h[5] = type.toByte(); h[7] = 1
            h[8] = (n shr 8).toByte(); h[9] = n.toByte()
            h[10] = 0xff.toByte(); h[11] = 0xff.toByte()
            out.write(h)
            if (lead) out.write(1)
            out.write(payload, offset, length)
            count += 20 + n
        }

        /** Команди сторінки: пакети типу 1A, кожен починається байтом 01. */
        fun ops(ops: ByteArray) {
            var off = 0
            do {
                val n = minOf(PACKET_DATA, ops.size - off)
                packet(0x1a, 2, ops, off, n, lead = true)
                off += n
            } while (off < ops.size)
        }
    }

    /** Кодувальник JBIG для однієї смуги: арифметичний QM-кодер T.82 з типовим передбаченням рядків. */
    private class Jbig {
        private val state = IntArray(1024)
        private val mps = IntArray(1024)
        private var c = 0L
        private var a = 0
        private var sc = 0
        private var ct = 0
        private var buffer = -1
        private lateinit var out: ByteArrayOutputStream

        fun encodeBand(rows: ByteArray, lines: Int, out: ByteArrayOutputStream) {
            this.out = out
            java.util.Arrays.fill(state, 0)
            java.util.Arrays.fill(mps, 0)
            resetCoder()
            val bpl = BYTES_PER_LINE
            var typicalBefore = 0
            for (y in 0 until lines) {
                val cur = y * bpl
                val prev = cur - bpl // рядок над смугою вважається білим
                var typical = 1
                if (y == 0) {
                    for (i in 0 until bpl) if (rows[i].toInt() != 0) { typical = 0; break }
                } else {
                    for (i in 0 until bpl) if (rows[cur + i] != rows[prev + i]) { typical = 0; break }
                }
                encode(TP_CONTEXT, if (typical == typicalBefore) 1 else 0)
                typicalBefore = typical
                if (typical == 0) {
                    var h1 = 0
                    var h2 = if (y == 0) 0 else (rows[prev].toInt() and 0xff) shl 8
                    var x = 0
                    for (j in 0 until bpl) {
                        h1 = h1 or (rows[cur + j].toInt() and 0xff)
                        if (y > 0 && j + 1 < bpl) h2 = h2 or (rows[prev + j + 1].toInt() and 0xff)
                        var k = 0
                        while (k < 8 && x < WIDTH) {
                            h1 = h1 shl 1
                            h2 = h2 shl 1
                            // 6 точок рядка вище (x-3…x+2) і 4 ліворуч у поточному
                            encode(((h2 shr 10) and 0x3f0) or ((h1 shr 9) and 0x00f), (h1 shr 8) and 1)
                            k++
                            x++
                        }
                    }
                }
                val last = y == lines - 1
                if ((y + 1) % STRIPE_LINES == 0 || last) flush(if (last) 3 else 2)
            }
        }

        private fun resetCoder() {
            c = 0; a = 0x10000; sc = 0; ct = 11; buffer = -1
        }

        /** Дані поточної смужки; нулі в її кінці драйвер не пише (декодер домислює їх сам). */
        private val pending = object : ByteArrayOutputStream(8192) {
            fun trimZeros() {
                while (count > 0 && buf[count - 1].toInt() == 0 && !(count > 1 && buf[count - 2] == 0xff.toByte())) count--
            }
        }

        private fun emit(b: Int) {
            pending.write(b)
            if (b == 0xff) pending.write(0) // байт FF у даних позначається парою FF 00
        }

        private fun byteOut() {
            val t = (c shr 19).toInt()
            if (t > 0xff) {
                if (buffer >= 0) emit(buffer + 1)
                repeat(sc) { pending.write(0) }
                sc = 0
                buffer = t and 0xff
            } else if (t == 0xff) {
                sc++
            } else {
                if (buffer >= 0) emit(buffer)
                repeat(sc) { emit(0xff) }
                sc = 0
                buffer = t
            }
            c = c and 0x7ffff
        }

        private fun encode(cx: Int, pix: Int) {
            val s = state[cx]
            val lsz = LSZ[s]
            a -= lsz
            if (pix != mps[cx]) {
                if (a >= lsz) { c += a; a = lsz }
                if (SWITCH[s] != 0) mps[cx] = 1 - mps[cx]
                state[cx] = NLPS[s]
            } else {
                if (a >= 0x8000) return
                if (a < lsz) { c += a; a = lsz }
                state[cx] = NMPS[s]
            }
            while (a < 0x8000) {
                a = a shl 1
                c = c shl 1
                if (--ct == 0) { byteOut(); ct = 8 }
            }
        }

        /** Кінець смужки: дописує хвіст кодера без зайвих нулів і маркер FF 02 (далі) чи FF 03 (скидання). */
        private fun flush(marker: Int) {
            val t = (a - 1 + c) and 0xffff0000L
            c = if (t < c) t + 0x8000 else t
            c = c shl ct
            if (c and 0xf8000000L != 0L) {
                if (buffer >= 0) emit(buffer + 1)
                if (c and 0x7fff800L != 0L) repeat(sc) { pending.write(0) }
            } else {
                if (buffer >= 0) emit(buffer)
                repeat(sc) { emit(0xff) }
            }
            if (c and 0x7fff800L != 0L) {
                emit(((c shr 19) and 0xff).toInt())
                if (c and 0x7f800L != 0L) emit(((c shr 11) and 0xff).toInt())
            }
            pending.trimZeros()
            pending.writeTo(out)
            pending.reset()
            out.write(0xff)
            out.write(marker)
            resetCoder()
        }
    }

    private const val TP_CONTEXT = 0x0e5

    // Таблиця станів QM-кодера (T.82, табл. 24): розмір меншого інтервалу, наступні стани, обмін MPS
    private val LSZ = intArrayOf(
        23069, 9606, 4372, 2059, 984, 474, 229, 111, 54, 26, 13, 6, 3, 1, 23167, 16165,
        11506, 8316, 6073, 4482, 3311, 2465, 1839, 1372, 1030, 771, 576, 433, 324, 245, 183, 138,
        104, 78, 59, 44, 23265, 18508, 14861, 12017, 9759, 7987, 6568, 5400, 4471, 3700, 3067, 2552,
        2145, 1798, 1485, 1246, 1039, 867, 724, 604, 504, 420, 352, 293, 246, 203, 171, 143,
        23314, 19716, 16684, 14296, 12264, 10556, 9081, 7903, 6825, 5966, 5156, 4508, 3947, 3409, 2998, 2624,
        22578, 19740, 17294, 15325, 13550, 11950, 10650, 9494, 21872, 19625, 17625, 15906, 14372, 12980, 11799, 22184,
        20294, 18405, 16847, 15421, 14174, 21041, 19471, 17977, 16734, 22055, 20711, 19333, 21911, 20559, 23056, 21794,
        23019,
    )
    private val NMPS = intArrayOf(
        1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 13, 15, 16,
        17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32,
        33, 34, 35, 9, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48,
        49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 32,
        65, 66, 67, 68, 69, 70, 71, 72, 73, 74, 75, 76, 77, 78, 79, 48,
        81, 82, 83, 84, 85, 86, 87, 71, 89, 90, 91, 92, 93, 94, 86, 96,
        97, 98, 99, 100, 93, 102, 103, 104, 99, 106, 107, 103, 109, 107, 111, 109,
        111,
    )
    private val NLPS = intArrayOf(
        1, 14, 16, 18, 20, 23, 25, 28, 30, 33, 35, 9, 10, 12, 15, 36,
        38, 39, 40, 42, 43, 45, 46, 48, 49, 51, 52, 54, 56, 57, 59, 60,
        62, 63, 32, 33, 37, 64, 65, 67, 68, 69, 70, 72, 73, 74, 75, 77,
        78, 79, 48, 50, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 61, 61,
        65, 80, 81, 82, 83, 84, 86, 87, 87, 72, 72, 74, 74, 75, 77, 77,
        80, 88, 89, 90, 91, 92, 93, 86, 88, 95, 96, 97, 99, 99, 93, 95,
        101, 102, 103, 104, 99, 105, 106, 107, 103, 105, 108, 109, 110, 111, 110, 112,
        112,
    )
    private val SWITCH = intArrayOf(
        1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 1,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0,
        1,
    )
}
