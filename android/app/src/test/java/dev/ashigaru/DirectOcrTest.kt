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
}
