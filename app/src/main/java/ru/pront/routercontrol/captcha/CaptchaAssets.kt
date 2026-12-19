package ru.pront.routercontrol.captcha

import android.content.res.AssetManager
import org.json.JSONObject

object CaptchaAssets {
    private const val FILE = "captcha_templates.json"

    fun load(assets: AssetManager): List<GlyphTemplate> {
        val json = assets.open(FILE).bufferedReader(Charsets.UTF_8).use { it.readText() }
        return parse(json)
    }

    fun parse(json: String): List<GlyphTemplate> {
        val root = JSONObject(json)
        val arr = root.getJSONArray("glyphs")
        val out = ArrayList<GlyphTemplate>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val w = o.getInt("w")
            val h = o.getInt("h")
            val rows = o.getString("bits").split("|")
            require(rows.size == h) { "Шаблон $i: ожидалось $h строк, получено ${rows.size}" }
            for (row in rows) require(row.length == w) { "Шаблон $i: ширина строки ${row.length} вместо $w" }
            out.add(GlyphTemplate(ch = o.getString("c"), width = w, height = h, rows = rows))
        }
        return out
    }
}
