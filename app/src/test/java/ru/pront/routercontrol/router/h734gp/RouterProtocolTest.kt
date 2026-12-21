package ru.pront.routercontrol.router.h734gp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.pront.routercontrol.router.WanMode

/**
 * JVM-тесты разбора HTML и тела формы H734GP.
 *
 * Проверяют протокол без Android и без роутера: поля входа, статус first.asp,
 * токен капчи и точное совпадение тела formWanTcpipSetup со снятым с реального роутера.
 */
class RouterProtocolTest {

    // Фрагмент реальной страницы входа H734GP (first.asp), включая некавыченные атрибуты и перенос в value.
    private val loginHtml = """
        <html><head><script>
        var ap_cur_mode = 0;
        var wan_connection  = 1;
        </script></head><body>
        <form action="/goform/formLogin" method="POST" name="formLogin" id="formLogin">
        <input type="text" id="id" name="id">
        <input type="password" id="passwd" name="passwd">
        <input type="text" id="captcha_code" name="captcha_code">
        <input type="hidden" id="enc_captcha_code" name="enc_captcha_code" />
        <input type="hidden" id="captcha_token" name="captcha_token" />
        <input type=text name="name" value="H734GP" class="input_r_t" readonly>
        <input type=text name="wan_ip" value="203.0.113.10" class="input_r_t" readonly>
        <input type=text name="dns_1" value="210.220.163.82
" class="input_r_t" readonly>
        <input type=text name="mode"
        value="DHCP"
        class="input_r_t" readonly>
        <input type=text name="link_status" id="link_status" value="" class="input_r_t" readonly>
        <input type=text name="version"
        value="1.10.01"
        class="input_r_t" readonly>
        <input type=text name="version"
        value="2027-01-22 04:25:00(Fri)" class="input_r_t" readonly>
        <input type="hidden" id="enc_id" name="enc_id">
        <input type="hidden" id="enc_pwd" name="enc_pwd">
        </form></body></html>
    """.trimIndent()

    /** Скрытые/readonly поля формы входа сохраняются, видимые и зашифрованные — пропускаются. */
    @Test
    fun parseLoginBaseFields_keepsServerFields_andSkipsVisibleAndEncoded() {
        val fields = RouterHtml.parseLoginBaseFields(loginHtml)
        assertNotNull(fields)
        val names = fields!!.map { it.first }
        assertEquals(listOf("name", "wan_ip", "dns_1", "mode", "link_status", "version", "version"), names)
        assertEquals("H734GP", fields.first { it.first == "name" }.second)
        assertEquals("203.0.113.10", fields.first { it.first == "wan_ip" }.second)
        assertEquals("210.220.163.82", fields.first { it.first == "dns_1" }.second)
        assertEquals("DHCP", fields.first { it.first == "mode" }.second)
        assertEquals("1.10.01", fields.first { it.first == "version" }.second)
        assertFalse(names.contains("id"))
        assertFalse(names.contains("passwd"))
        assertFalse(names.contains("captcha_code"))
        assertFalse(names.contains("enc_id"))
        assertFalse(names.contains("enc_pwd"))
        assertFalse(names.contains("enc_captcha_code"))
        assertFalse(names.contains("captcha_token"))
    }

    /** Если на странице нет формы formLogin, разбор возвращает null. */
    @Test
    fun parseLoginBaseFields_returnsNullWhenNoLoginForm() {
        assertNull(RouterHtml.parseLoginBaseFields("<html><body>404</body></html>"))
    }

    /** Статус first.asp: wan_connection=1, режим DHCP и IP читаются корректно. */
    @Test
    fun parseStatus_readsModeIpAndConnection() {
        val status = RouterHtml.parseStatus(loginHtml)
        assertNotNull(status)
        assertEquals(1, status!!.wanConnection)
        assertEquals("DHCP", status.mode)
        assertEquals("203.0.113.10", status.wanIp)
        assertTrue(status.isOnline)
        assertTrue(status.isDhcp)
    }

    /** Выключенный интернет: wan_connection=0 и режим STATIC. */
    @Test
    fun parseStatus_staticDisconnected() {
        val html = """
            <script>var ap_cur_mode = 0; var wan_connection  = 0; var opmode=0 ;</script>
            <input type=text name="mode" value="STATIC" class="x" readonly>
            <input type=text name="wan_ip" value="172.2.1.1" class="x" readonly>
        """.trimIndent()
        val status = RouterHtml.parseStatus(html)!!
        assertFalse(status.isOnline)
        assertFalse(status.isDhcp)
        assertEquals("STATIC", status.mode)
    }

    /** Страница без переменной wan_connection не считается статусом. */
    @Test
    fun parseStatus_returnsNullOnGarbage() {
        assertNull(RouterHtml.parseStatus("<html></html>"))
    }

    /** Токен капчи извлекается из JS-строки captcha.asp. */
    @Test
    fun parseCaptchaToken_fromIframeScript() {
        val html = """
            <script>
            function captcha_img() {
              const tokenInput = window.parent.document.getElementById('captcha_token');
              tokenInput.value = `F170245B62245E284F12`;
            }
            </script>
        """.trimIndent()
        assertEquals("F170245B62245E284F12", RouterHtml.parseCaptchaToken(html))
    }

    /** Запасной поиск 20-символьного hex-токена и отказ на странице без токена. */
    @Test
    fun parseCaptchaToken_fallbackHex() {
        assertEquals("ABCDEF0123456789ABCD", RouterHtml.parseCaptchaToken("<div>ABCDEF0123456789ABCD</div>"))
        assertNull(RouterHtml.parseCaptchaToken("<html>no token</html>"))
    }

    /** Тело формы WAN побайтно совпадает с реальным запросом H734GP. */
    @Test
    fun buildWanSetupBody_matchesCapturedProtocol() {
        val off = buildWanSetupBody(WanMode.STATIC)
        assertEquals(
            "wanType=fixedIp&hostName=H734GP%2FNAT%2FNA&wan_ip=172.2.1.1&wan_mask=255.255.255.0" +
                "&wan_gateway=172.2.1.254&jumboMtuSize=9000&dhcpMtuSize=1500&fixedIpMtuSize=1500" +
                "&dnsMode=dnsManual&dns2=&cmd=save_only&submit-url=%2Ftcpipwan.asp&save_only=%C0%FA%C0%E5",
            off,
        )
        val on = buildWanSetupBody(WanMode.DHCP)
        assertTrue(on.startsWith("wanType=autoIp&"))
    }
}
