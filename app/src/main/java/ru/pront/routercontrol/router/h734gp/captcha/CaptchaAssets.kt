package ru.pront.routercontrol.router.h734gp.captcha

import android.content.res.AssetManager
import org.json.JSONObject

/**
 * Загрузка шаблонов капчи H734GP из `assets/captcha_templates.json`.
 *
 * Почему внутри пакета драйвера:
 * - шаблоны (29 глифов, 152 проверенных образца) — часть протокола именно H734GP;
 * - другой модели роутера этот файл не нужен, поэтому он не должен быть
 *   общеприложенческим ресурсом;
 * - парсер отделён от `AssetManager`, чтобы формат шаблонов можно было проверить на JVM.
 */
object CaptchaAssets {
    /** Имя файла шаблонов в assets; совпадает с файлом, проверенным тестами. */
    private const val FILE = "captcha_templates.json"

    /** Читает JSON из assets и возвращает список эталонных глифов. */
    fun load(assets: AssetManager): List<GlyphTemplate> {
        // Читаем один раз при ленивой инициализации драйвера: файл небольшой,
        // но повторное чтение на каждую капчу было бы лишним.
        val json = assets.open(FILE).bufferedReader(Charsets.UTF_8).use { it.readText() }
        return parse(json)
    }

    /** Разбирает JSON шаблонов и проверяет согласованность размеров каждого глифа. */
    fun parse(json: String): List<GlyphTemplate> {
        val root = JSONObject(json)
        val arr = root.getJSONArray("glyphs")
        val out = ArrayList<GlyphTemplate>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            // w/h — размеры маски, bits — строки '0'/'1', разделённые '|'.
            val w = o.getInt("w")
            val h = o.getInt("h")
            val rows = o.getString("bits").split("|")
            // Проверяем формат сразу: битый шаблон должен упасть при загрузке,
            // а не дать молча неверное распознавание во время входа в роутер.
            require(rows.size == h) { "Шаблон $i: ожидалось $h строк, получено ${rows.size}" }
            for (row in rows) require(row.length == w) { "Шаблон $i: ширина строки ${row.length} вместо $w" }
            out.add(GlyphTemplate(ch = o.getString("c"), width = w, height = h, rows = rows))
        }
        return out
    }
}
