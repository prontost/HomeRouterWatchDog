package ru.pront.routercontrol.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM-тесты нормализации и валидации runtime-настроек отладочного бэкенда.
 * Проверяют, что адрес с `/probe` и завершающими слэшами приводится к корню,
 * а заведомо битые URL отклоняются до сохранения.
 */
class DebugConfigTest {
    /** Нормализация убирает пробелы, слэши и суффикс `/probe`. */
    @Test
    fun normalizeRootStripsProbeAndSlashes() {
        assertEquals("", DebugConfig.normalizeRoot("   "))
        assertEquals("http://100.64.0.1:8787", DebugConfig.normalizeRoot(" http://100.64.0.1:8787/ "))
        assertEquals("http://100.64.0.1:8787", DebugConfig.normalizeRoot("http://100.64.0.1:8787/probe"))
        assertEquals("http://100.64.0.1:8787", DebugConfig.normalizeRoot("http://100.64.0.1:8787/probe/"))
        assertEquals("https://vps.example", DebugConfig.normalizeRoot("https://vps.example///"))
    }

    /** Валидация требует адрес/токен только при включённом режиме и всегда проверяет URL. */
    @Test
    fun validateChecksEnabledFieldsAndUrl() {
        assertNull(DebugConfig.validate(false, "", ""))
        assertNotNull(DebugConfig.validate(true, "", "token"))
        assertNotNull(DebugConfig.validate(true, "http://1.2.3.4:8787", ""))
        assertNotNull(DebugConfig.validate(true, "ftp://1.2.3.4", "token"))
        assertNotNull(DebugConfig.validate(false, "not-a-url", ""))
        assertNull(DebugConfig.validate(true, "http://1.2.3.4:8787/probe/", "token"))
    }
}
