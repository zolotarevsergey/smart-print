package uk.mwms1488.print

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream

/**
 * Звіряє [CanonBdl] зі справжнім драйвером Canon: `*.bdl` — вихід фільтра `capdftopdl` для MF3010,
 * `*.raster.gz` — растр сторінок, розкодований із тих самих завдань. Наш код має видати ті самі байти.
 */
class CanonBdlTest {
    private class Packet(val type: Int, val flag: Int, val payload: ByteArray)

    private fun res(name: String): ByteArray = javaClass.getResourceAsStream("/canon/$name")!!.use { it.readBytes() }

    private fun packets(d: ByteArray): List<Packet> {
        val out = ArrayList<Packet>()
        var i = 0
        while (i < d.size) {
            check(d[i] == 0xcd.toByte() && d[i + 1] == 0xca.toByte()) { "не пакет на $i" }
            val n = ((d[i + 8].toInt() and 0xff) shl 8) or (d[i + 9].toInt() and 0xff)
            out += Packet(d[i + 5].toInt(), d[i + 3].toInt(), d.copyOfRange(i + 20, i + 20 + n))
            i += 20 + n
        }
        return out
    }

    /** Потік команд сторінок: вміст пакетів 1A без першого байта 01 (межі пакетів драйвер ставить як прийдеться). */
    private fun ops(ps: List<Packet>): ByteArray {
        val o = ByteArrayOutputStream()
        ps.filter { it.type == 0x1a }.forEach { o.write(it.payload, 1, it.payload.size - 1) }
        return o.toByteArray()
    }

    private fun check(name: String, title: String, pages: Int) {
        val expected = res("$name.bdl")
        val raster = GZIPInputStream(res("$name.raster.gz").inputStream()).use { it.readBytes() }
        assertEquals(pages.toLong() * CanonBdl.HEIGHT * CanonBdl.BYTES_PER_LINE, raster.size.toLong())
        val exp = packets(expected)
        val time = exp[0].payload.let { it.copyOfRange(it.size - 8, it.size) }

        val out = ByteArrayOutputStream()
        val length = CanonBdl.write(out, title, pages, { page, band, lines, rows ->
            val from = (page * CanonBdl.HEIGHT + band * CanonBdl.BAND_LINES) * CanonBdl.BYTES_PER_LINE
            System.arraycopy(raster, from, rows, 0, lines * CanonBdl.BYTES_PER_LINE)
        }, host = "TestHost-MacBook", time = time)
        val got = packets(out.toByteArray())
        assertEquals(out.size().toLong(), length)

        assertArrayEquals("команди сторінок", ops(exp), ops(got))
        // решта пакетів — один в один, крім поля з довжиною завдання (у драйвера інші межі пакетів 1A)
        val e = exp.filter { it.type != 0x1a }
        val g = got.filter { it.type != 0x1a }
        assertEquals(e.size, g.size)
        for (i in e.indices) {
            assertEquals("тип пакета $i", e[i].type, g[i].type)
            if (i == e.size - 2) {
                assertArrayEquals(byteArrayOf(0x07, 0xd6.toByte()), g[i].payload.copyOf(2))
                val total = g[i].payload.drop(2).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
                assertEquals(out.size().toLong(), total)
            } else {
                assertArrayEquals("пакет $i типу ${e[i].type}", e[i].payload, g[i].payload)
            }
        }
    }

    @Test fun text() = check("text", "text", 1)
    @Test fun halftone() = check("gray", "gray", 1)
    @Test fun twoPages() = check("two", "two", 2)
}
