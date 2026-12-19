package ru.pront.routercontrol.captcha

sealed class CaptchaSolution {
    data class Success(val text: String) : CaptchaSolution()
    data class Failure(val reason: String) : CaptchaSolution()
}

data class GlyphTemplate(
    val ch: String,
    val width: Int,
    val height: Int,
    val rows: List<String>,
)

/**
 * Распознавание капчи H734GP полностью на устройстве.
 *
 * Капча рендерится детерминированным шрифтом без искажений: 8 символов, алфавит из 29 глифов.
 * Сначала ищем точное совпадение битовой маски глифа с эталоном, при несовпадении — сравниваем
 * по IoU с небольшими сдвигами (устойчивость к порогу яркости/сглаживанию).
 * Не требует Android API и тестируется на JVM.
 */
class CaptchaSolver(
    templates: List<GlyphTemplate>,
    private val expectedGlyphs: Int = 8,
) {
    private class Prepared(val ch: String, val w: Int, val h: Int, val rows: List<BooleanArray>, val inkCount: Int, val signature: String)

    private val prepared: List<Prepared>
    private val exact: Map<String, String>

    init {
        require(templates.isNotEmpty()) { "Список шаблонов капчи пуст" }
        val list = templates.map { t ->
            val rows = t.rows.map { row -> BooleanArray(t.width) { i -> row.getOrElse(i) { '0' } == '1' } }
            Prepared(
                ch = t.ch,
                w = t.width,
                h = t.height,
                rows = rows,
                inkCount = rows.sumOf { row -> row.count { it } },
                signature = signature(t.width, t.height, t.rows),
            )
        }
        prepared = list
        exact = list.associate { it.signature to it.ch }
    }

    fun solve(width: Int, height: Int, argb: IntArray): CaptchaSolution {
        if (width <= 0 || height <= 0 || argb.size < width * height) {
            return CaptchaSolution.Failure("Некорректное изображение капчи")
        }

        val ink = Array(height) { BooleanArray(width) }
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                val c = argb[rowOffset + x]
                val a = (c ushr 24) and 0xFF
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                if (a > 100 && (r + g + b) / 3 < 128) {
                    ink[y][x] = true
                }
            }
        }

        val columnHasInk = BooleanArray(width)
        for (x in 0 until width) {
            for (y in 0 until height) {
                if (ink[y][x]) {
                    columnHasInk[x] = true
                    break
                }
            }
        }

        val glyphs = ArrayList<Glyph>(expectedGlyphs)
        var x = 0
        while (x < width) {
            if (!columnHasInk[x]) {
                x++
                continue
            }
            val x0 = x
            while (x < width && columnHasInk[x]) x++
            val x1 = x - 1
            var y0 = height
            var y1 = -1
            for (yy in 0 until height) {
                for (xx in x0..x1) {
                    if (ink[yy][xx]) {
                        if (yy < y0) y0 = yy
                        if (yy > y1) y1 = yy
                    }
                }
            }
            if (y1 < y0) continue
            val gw = x1 - x0 + 1
            val gh = y1 - y0 + 1
            val rows = ArrayList<String>(gh)
            val boolRows = ArrayList<BooleanArray>(gh)
            for (yy in y0..y1) {
                val sb = StringBuilder(gw)
                val br = BooleanArray(gw)
                for (xx in x0..x1) {
                    val v = ink[yy][xx]
                    br[xx - x0] = v
                    sb.append(if (v) '1' else '0')
                }
                rows.add(sb.toString())
                boolRows.add(br)
            }
            glyphs.add(Glyph(gw, gh, rows, boolRows))
            if (glyphs.size > expectedGlyphs) {
                return CaptchaSolution.Failure("На изображении больше $expectedGlyphs символов")
            }
        }

        if (glyphs.size != expectedGlyphs) {
            return CaptchaSolution.Failure("Найдено ${glyphs.size} символов вместо $expectedGlyphs")
        }

        val result = StringBuilder(expectedGlyphs)
        for ((index, g) in glyphs.withIndex()) {
            val sig = signature(g.w, g.h, g.rowsText)
            val ch = exact[sig] ?: fuzzyMatch(g.w, g.h, g.rowsBool, g.inkCount)
                ?: return CaptchaSolution.Failure("Не удалось распознать символ №${index + 1}")
            result.append(ch)
        }
        return CaptchaSolution.Success(result.toString())
    }

    private class Glyph(
        val w: Int,
        val h: Int,
        val rowsText: List<String>,
        val rowsBool: List<BooleanArray>,
    ) {
        val inkCount: Int = rowsBool.sumOf { row -> row.count { it } }
    }

    private fun fuzzyMatch(gW: Int, gH: Int, g: List<BooleanArray>, gInk: Int): String? {
        var best = -1.0
        var second = -1.0
        var bestChar: String? = null
        for (t in prepared) {
            val score = similarity(gW, gH, g, gInk, t)
            if (score > best) {
                second = best
                best = score
                bestChar = t.ch
            } else if (score > second) {
                second = score
            }
        }
        return if (bestChar != null && best >= FUZZY_MIN_SCORE && best - second >= FUZZY_MIN_MARGIN) bestChar else null
    }

    private fun similarity(gW: Int, gH: Int, g: List<BooleanArray>, gInk: Int, t: Prepared): Double {
        var best = 0.0
        for (dy in -1..1) {
            for (dx in -1..1) {
                var inter = 0
                for (ty in 0 until t.h) {
                    val gy = ty - dy
                    if (gy !in 0 until gH) continue
                    val tRow = t.rows[ty]
                    val gRow = g[gy]
                    for (tx in 0 until t.w) {
                        if (!tRow[tx]) continue
                        val gx = tx - dx
                        if (gx in 0 until gW && gRow[gx]) inter++
                    }
                }
                val union = gInk + t.inkCount - inter
                if (union > 0) {
                    val score = inter.toDouble() / union
                    if (score > best) best = score
                }
            }
        }
        return best
    }

    private fun signature(w: Int, h: Int, rows: List<String>): String =
        buildString(w * h + h + 8) {
            append(w).append('x').append(h).append(':')
            for (i in rows.indices) {
                if (i > 0) append('|')
                append(rows[i])
            }
        }

    private companion object {
        const val FUZZY_MIN_SCORE = 0.80
        const val FUZZY_MIN_MARGIN = 0.05
    }
}
