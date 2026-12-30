package dev.ashigaru

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectOcrTest {
    @Test
    fun readsBothOnOneLine() {
        val info = parseDirectInfo("Wi-Fi Direct-Info\nSSID: DIRECT-AbCd:Ef12\nPasswort: Xy12Zz89")
        assertEquals("DIRECT-AbCd:Ef12", info.ssid)
        assertEquals("Xy12Zz89", info.password)
        assertTrue(info.complete)
    }

    @Test
    fun readsLabelsWithValuesOnTheNextLine() {
        val info = parseDirectInfo("SSID\nDIRECT-1234abcd\nPasswort\nQwErTy12")
        assertEquals("DIRECT-1234abcd", info.ssid)
        assertEquals("QwErTy12", info.password)
    }

    @Test
    fun readsEnglishAndParentheses() {
        val info = parseDirectInfo("Wi-Fi Direct Info\nName (SSID): DIRECT-xy12:ILCE-7M4\nPassword: 9aBcD3fG")
        assertEquals("DIRECT-xy12:ILCE-7M4", info.ssid)
        assertEquals("9aBcD3fG", info.password)
    }

    @Test
    fun readsStandaloneCodeWithoutLabel() {
        val info = parseDirectInfo("DIRECT-Ab12Cd34\nAb12Cd34")
        assertEquals("DIRECT-Ab12Cd34", info.ssid)
        assertEquals("Ab12Cd34", info.password)
    }

    @Test
    fun keepsModelNumbersOutOfThePassword() {
        val info = parseDirectInfo("Wi-Fi Direct-Info\nSSID: DIRECT-12345678\nModell ILCE6700")
        assertEquals("DIRECT-12345678", info.ssid)
        assertNull(info.password)
        assertFalse(info.complete)
    }

    @Test
    fun normalizesOcrPrefixDashAndSpacedCode() {
        val info = parseDirectInfo("direct—AbCd1234\nPasswort: Ab12 Cd34")
        assertEquals("DIRECT-AbCd1234", info.ssid)
        assertEquals("Ab12Cd34", info.password)
    }

    @Test
    fun fillsMissingPartOnly() {
        val known = DirectInfo("DIRECT-AbCd1234", null)
        assertEquals(DirectInfo("DIRECT-AbCd1234", "Xy12Zz89"), known.fill(parseDirectInfo("Passwort: Xy12Zz89")))
    }

    @Test
    fun readsTheZvE10DirectScreen() {
        // As on a ZV-E10: no colon after the labels, "Wi-Fi Direct-Infos" in the title, name and password below.
        val text = """
            Wi-Fi Direct-Infos
            Verbindungsgerät bedienen und mit dem
            Gerät verbinden.
            SSID DIRECT-BnZ0:ZV-E10
            Passwort aF2PLZ4W
            Gerätename ZV-E10
            Mit QR Code verbinden MENU
        """.trimIndent()
        val info = parseDirectInfo(text)
        assertEquals("DIRECT-BnZ0:ZV-E10", info.ssid)
        assertEquals("aF2PLZ4W", info.password)
        assertTrue(info.complete)
    }

    @Test
    fun notConfusedByTitleWithoutDigits() {
        val info = parseDirectInfo("Wi-Fi Direct-Infos\nSSID DIRECT-AbCd:EfGh\nPasswort Xy12Zz89")
        assertEquals("DIRECT-AbCd:EfGh", info.ssid)
        assertEquals("Xy12Zz89", info.password)
    }

    @Test
    fun readsStandardWifiQr() {
        val info = parseDirectQr("WIFI:T:WPA2;S:DIRECT-BnZ0:ZV-E10;P:aF2PLZ4W;;")
        assertEquals("DIRECT-BnZ0:ZV-E10", info.ssid)
        assertEquals("aF2PLZ4W", info.password)
        assertTrue(info.complete)
    }

    @Test
    fun readsWifiQrWithEscapedSemicolon() {
        val info = parseDirectQr("""WIFI:T:WPA;S:DIRECT-Ab12\;Ef34;P:aF2PLZ4W;;""")
        assertEquals("DIRECT-Ab12;Ef34", info.ssid)
        assertEquals("aF2PLZ4W", info.password)
    }

    @Test
    fun readsJsonQr() {
        val info = parseDirectQr("""{"ssid":"DIRECT-BnZ0:ZV-E10","password":"aF2PLZ4W"}""")
        assertEquals("DIRECT-BnZ0:ZV-E10", info.ssid)
        assertEquals("aF2PLZ4W", info.password)
        val spaced = parseDirectQr("""{ "SSID": "DIRECT-Ab12:Ef34", "Password": "Xy12Zz89" }""")
        assertEquals("DIRECT-Ab12:Ef34", spaced.ssid)
        assertEquals("Xy12Zz89", spaced.password)
    }

    @Test
    fun readsJsonWithOtherKeysInAnyOrder() {
        val info = parseDirectQr("""{"type":"wifi","pwd":"aF2PLZ4W","ssid":"DIRECT-Ab12:Ef34","model":"ZV-E10"}""")
        assertEquals("DIRECT-Ab12:Ef34", info.ssid)
        assertEquals("aF2PLZ4W", info.password)
    }

    @Test
    fun readsUrlQueryQr() {
        val info = parseDirectQr("https://cam.example/direct?ssid=DIRECT-Ab12%3AEf34&password=aF2PLZ4W")
        assertEquals("DIRECT-Ab12:Ef34", info.ssid)
        assertEquals("aF2PLZ4W", info.password)
    }

    @Test
    fun readsPlainQrText() {
        val info = parseDirectQr("DIRECT-BnZ0:ZV-E10\naF2PLZ4W")
        assertEquals("DIRECT-BnZ0:ZV-E10", info.ssid)
        assertEquals("aF2PLZ4W", info.password)
    }

    @Test
    fun ignoresUnrelatedQrContent() {
        assertEquals(DirectInfo(), parseDirectQr("https://example.com/hello"))
        assertEquals(DirectInfo(), parseDirectQr(""))
    }

    @Test
    fun sonyQrOfThePcRemotePageHasNoCredentials() {
        // Exactly what the ZV-E10 QR code on the Wi-Fi Direct info page contains (decoded from the photo).
        assertEquals(DirectInfo(), parseDirectQr("W01:S:;P:;C:;M:DCFE23E58689;"))
        val filled = parseDirectQr("W01:S:DIRECT-BnZ0:ZV-E10;P:aF2PLZ4W;C:;M:DCFE23E58689;")
        assertEquals("DIRECT-BnZ0:ZV-E10", filled.ssid)
        assertEquals("aF2PLZ4W", filled.password)
    }

    @Test
    fun doesNotTakeVerbindenForThePassword() {
        // OCR of the QR page: its bottom line says "Per Passwort verbinden" and must not become the password.
        val qrPage = """
            Wi-Fi Direct-Infos
            Verbindungsgerät bedienen
            und den QR Code mit der
            dafür vorgesehenen
            Applikation scannen.
            SSID DIRECT-BnZ0:ZV-E10
            Per Passwort verbinden MENU
        """.trimIndent()
        val info = parseDirectInfo(qrPage)
        assertEquals("DIRECT-BnZ0:ZV-E10", info.ssid)
        assertNull(info.password)
        assertFalse(info.complete)
        // The SSID from the QR page plus the password page then complete each other.
        val merged = info.fill(parseDirectInfo("SSID DIRECT-BnZ0:ZV-E10\nPasswort aF2PLZ4W"))
        assertEquals("aF2PLZ4W", merged.password)
        assertTrue(merged.complete)
    }
}
