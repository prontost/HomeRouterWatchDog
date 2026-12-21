package ru.pront.routercontrol.router.h734gp.captcha

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * Проверка распознавания капчи на реальных образцах H734GP.
 * Образцы хранятся как gzip от массива ARGB (4 байта на пиксель, big-endian), 287×50.
 */
class CaptchaSolverTest {

    /** Загружает те же 29 шаблонов, что и приложение, из assets. */
    private fun loadTemplates(): List<GlyphTemplate> {
        val file = File("src/main/assets/captcha_templates.json")
        assertTrue("Не найден файл шаблонов: ${file.absolutePath}", file.exists())
        val root = JSONObject(file.readText(Charsets.UTF_8))
        val arr = root.getJSONArray("glyphs")
        val out = ArrayList<GlyphTemplate>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                GlyphTemplate(
                    ch = o.getString("c"),
                    width = o.getInt("w"),
                    height = o.getInt("h"),
                    rows = o.getString("bits").split("|"),
                )
            )
        }
        return out
    }

    /** Создаёт распознаватель и проверяет, что шаблоны уникальны. */
    private fun solver(): CaptchaSolver {
        val templates = loadTemplates()
        assertEquals(29, templates.size)
        assertEquals(29, templates.map { it.ch }.toSet().size)
        return CaptchaSolver(templates)
    }

    /** Формат файла: big-endian int32 width, int32 height, затем ARGB (4 байта на пиксель). */
    private fun loadPixels(name: String): Triple<Int, Int, IntArray> {
        val file = File("src/test/resources/captcha/$name.argb.gz")
        assertTrue("Не найден образец $name", file.exists())
        val bytes = GZIPInputStream(file.inputStream().buffered()).use { it.readBytes() }
        assertTrue("Слишком короткий образец $name", bytes.size >= 8)
        fun be32(o: Int): Int =
            ((bytes[o].toInt() and 0xFF) shl 24) or
                ((bytes[o + 1].toInt() and 0xFF) shl 16) or
                ((bytes[o + 2].toInt() and 0xFF) shl 8) or
                (bytes[o + 3].toInt() and 0xFF)
        val width = be32(0)
        val height = be32(4)
        assertTrue("Некорректный размер образца $name: ${width}x$height", width in 1..1000 && height in 1..1000)
        assertEquals("Размер данных образца $name", 8 + width * height * 4, bytes.size)
        val out = IntArray(width * height)
        for (i in out.indices) {
            val o = 8 + i * 4
            out[i] = ((bytes[o].toInt() and 0xFF) shl 24) or
                ((bytes[o + 1].toInt() and 0xFF) shl 16) or
                ((bytes[o + 2].toInt() and 0xFF) shl 8) or
                (bytes[o + 3].toInt() and 0xFF)
        }
        return Triple(width, height, out)
    }

    /** Главный тест: все 152 реальных образца распознаются точно. */
    @Test
    fun recognizesAll152SampleCaptchasExactly() {
        val expectedFile = File("src/test/resources/captcha/expected.txt")
        assertTrue("Не найден файл меток: ${expectedFile.absolutePath}", expectedFile.exists())
        val expected = expectedFile.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .associate { line ->
                val parts = line.split(Regex("\\s+"), limit = 2)
                parts[0] to parts[1]
            }
        assertEquals("Количество образцов", 152, expected.size)
        assertEquals("Уникальность имён", 152, expected.keys.size)

        val solver = solver()
        val failures = ArrayList<String>()
        for ((name, code) in expected) {
            val (width, height, pixels) = loadPixels(name)
            when (val solution = solver.solve(width, height, pixels)) {
                is CaptchaSolution.Success -> if (solution.text != code) {
                    failures.add("$name: получено ${solution.text}, ожидалось $code")
                }
                is CaptchaSolution.Failure -> failures.add("$name: ошибка ${solution.reason}")
            }
        }
        assertTrue("Ошибки распознавания:\n" + failures.joinToString("\n"), failures.isEmpty())
    }

    /** Свежий живой образец с роутера распознаётся без ошибки. */
    @Test
    fun recognizesFreshLiveCaptchaFromRouter() {
        val (width, height, pixels) = loadPixels("live")
        val solution = solver().solve(width, height, pixels)
        assertTrue("live: получено $solution", solution is CaptchaSolution.Success)
        println("LIVE_CAPTCHA=${(solution as CaptchaSolution.Success).text}")
    }

    /** Пустое белое изображение даёт Failure, а не исключение. */
    @Test
    fun blankImageFailsGracefully() {
        val solver = solver()
        val pixels = IntArray(287 * 50) { 0xFFFFFFFF.toInt() }
        val solution = solver.solve(287, 50, pixels)
        assertTrue(solution is CaptchaSolution.Failure)
    }

    /** Нулевые размеры дают Failure, а не падение. */
    @Test
    fun wrongDimensionsFailGracefully() {
        val solver = solver()
        assertTrue(solver.solve(0, 0, IntArray(0)) is CaptchaSolution.Failure)
    }
}
