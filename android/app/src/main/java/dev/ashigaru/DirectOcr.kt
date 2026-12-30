package dev.ashigaru

/** What the camera's Wi-Fi Direct info screen shows. Both fields may be null until read. */
data class DirectInfo(val ssid: String? = null, val password: String? = null) {
    val complete: Boolean get() = ssid != null && password != null

    /** Keeps what is already known, adds what was read now. */
    fun fill(other: DirectInfo) = DirectInfo(ssid ?: other.ssid, password ?: other.password)
}

private val DIRECT = Regex("""(?i)DIRECT[-–—:]\s?[A-Za-z0-9:_-]{2,}""")
private val SSID_LABEL = Regex("""(?i)(?:name\s*\(\s*ssid\s*\)|\bssid\b|\bnetzwerkname\b)""")
private val PASS_LABEL = Regex("""(?i)(?:\bpasswort\b|\bpassword\b|\bkennwort\b|\bschlüssel\b|\bschluessel\b)""")
private val PASS_INLINE = Regex(
    """(?i)(?:\bpasswort\b|\bpassword\b|\bkennwort\b|\bschlüssel\b|\bschluessel\b)\s*[:.\-=]?\s*([A-Za-z0-9!@#$%^&*_+\-]{8,63})""",
)
private val EIGHT = Regex("""^[A-Za-z0-9]{8}$""")

/** Words on the camera's screen that sit next to "Passwort" but are not the password. */
private val NOT_PASSWORDS = setOf(
    "verbinden", "anzeigen", "verbergen", "andern", "ändern", "kopieren", "eingeben", "loschen", "löschen",
    "vergessen", "speichern", "abbrechen", "zuruck", "zurück", "passwort", "password", "kennwort",
    "schluessel", "schlüssel", "qrcode", "weiter", "oeffnen", "öffnen",
)

private fun plausiblePassword(s: String): Boolean =
    s.length in 8..63 && s.none { it.isWhitespace() } && s.all { it.isLetterOrDigit() || it in "!@#$%^&*_+-" } &&
        s.lowercase() !in NOT_PASSWORDS

/** Stricter for text read off the screen: a real code has a digit or a capital, not a word like "verbinden". */
private fun looksLikeOcrPassword(s: String): Boolean =
    plausiblePassword(s) && (s.any { it.isDigit() } || s.any { it.isUpperCase() })

private fun scrub(s: String): String = s.trim().trim('•', '·', '–', '—', '_').trim()

/**
 * Reads SSID and password out of any text on the camera's Wi-Fi Direct info screen. The screen differs a
 * little between models and languages: label and value may share a line or sit on two lines.
 */
fun parseDirectInfo(text: String): DirectInfo {
    val lines = text.lines().map(::scrub).filter { it.isNotEmpty() }
    var ssid: String? = null
    var pass: String? = null

    // The camera's own network name always starts with DIRECT-; that is the surest thing on the screen.
    // "Wi-Fi Direct-Info" also starts like that, so words like Info are skipped and a name with digits wins.
    val notNames = setOf("info", "infos", "information", "remote", "setting", "settings", "control")
    var fallback: String? = null
    for (m in DIRECT.findAll(text)) {
        val raw = m.value.replace(" ", "")
        val cut = raw.indexOfFirst { it == '-' || it == '–' || it == '—' || it == ':' }
        val suffix = raw.substring(cut + 1).trimEnd(':', '.', ',', ';')
        val name = "DIRECT-$suffix"
        if (name.length <= 7 || suffix.lowercase() in notNames) continue
        if (suffix.any { it.isDigit() }) {
            ssid = name
            break
        }
        if (fallback == null) fallback = name
    }
    if (ssid == null) ssid = fallback
    if (ssid == null) {
        for ((i, line) in lines.withIndex()) {
            val m = SSID_LABEL.find(line) ?: continue
            val after = line.substring(m.range.last + 1).trim().trimStart(':', '.', '=').trim()
            val cand = (after.ifEmpty { lines.getOrNull(i + 1).orEmpty() }).substringBefore(' ').trim(',', ';')
            if (cand.length in 3..63 && !PASS_LABEL.containsMatchIn(cand) && !cand.equals("ssid", true)) {
                ssid = cand
                break
            }
        }
    }

    // Password on the same line as its label, or on the line below it.
    PASS_INLINE.find(text)?.groupValues?.get(1)?.let { if (looksLikeOcrPassword(it)) pass = it }
    if (pass == null) {
        for ((i, line) in lines.withIndex()) {
            val m = PASS_LABEL.find(line) ?: continue
            val rest = line.substring(m.range.last + 1)
            val inline = rest.trimStart(':', '.', '=', '-', ' ').substringBefore(' ').trim(',', ';')
            val squeezed = rest.filterNot { it.isWhitespace() }.trimStart(':', '.', '=', '-').trim(',', ';')
            val next = lines.getOrNull(i + 1)?.let { s -> listOf(s, s.filterNot { it.isWhitespace() }) }
            val cand = when {
                looksLikeOcrPassword(inline) -> inline
                // OCR sometimes puts a space into an 8-character code ("aF2P LZ4W"); never glue whole words together.
                squeezed.length == 8 && looksLikeOcrPassword(squeezed) -> squeezed
                else -> next?.firstOrNull { looksLikeOcrPassword(it) && !it.contains("DIRECT", true) }
            }
            if (cand != null) {
                pass = cand
                break
            }
        }
    }
    // Last resort: the 8-character code standing alone, as Sony prints it (mixed letters and digits).
    if (pass == null) {
        pass = lines.firstOrNull { line ->
            val t = line.trim(',', '.', ';')
            EIGHT.matches(t) && t.any { it.isLowerCase() } && t.any { it.isUpperCase() } && t.any { it.isDigit() } &&
                !t.contains("DIRECT", true)
        }
    }
    return DirectInfo(ssid, pass)
}

private fun unquote(s: String): String {
    if ('%' !in s) return s
    val out = StringBuilder()
    var i = 0
    while (i < s.length) {
        val c = s[i]
        if (c == '%' && i + 2 < s.length) {
            val v = s.substring(i + 1, i + 3).toIntOrNull(16)
            if (v != null) {
                out.append(v.toChar())
                i += 3
                continue
            }
        }
        out.append(c)
        i++
    }
    return out.toString()
}

/** Fields of a standard Wi-Fi QR code (WIFI:T:WPA;S:...;P:...;;), escapes like \; resolved. */
private fun wifiQrFields(s: String): Map<String, String> {
    val body = s.substringAfter(':')
    val out = LinkedHashMap<String, String>()
    val cur = StringBuilder()
    val fields = ArrayList<String>()
    var esc = false
    for (ch in body) {
        when {
            esc -> {
                cur.append(ch)
                esc = false
            }
            ch == '\\' -> esc = true
            ch == ';' -> {
                fields += cur.toString()
                cur.clear()
            }
            else -> cur.append(ch)
        }
    }
    if (cur.isNotEmpty()) fields += cur.toString()
    for (f in fields) {
        val i = f.indexOf(':')
        if (i > 0) out[f.substring(0, i).uppercase()] = f.substring(i + 1)
    }
    return out
}

/**
 * Reads what the camera's Wi-Fi Direct QR code holds. Covers the standard Wi-Fi QR code
 * (WIFI:T:WPA;S:…;P:…;;), JSON or query parameters with ssid/password keys, and plain text.
 */
fun parseDirectQr(raw: String): DirectInfo {
    val text = raw.trim()
    if (text.isEmpty()) return DirectInfo()
    var ssid: String? = null
    var pass: String? = null

    if (text.startsWith("WIFI:", ignoreCase = true)) {
        val f = wifiQrFields(text)
        f["S"]?.trim()?.takeIf { it.isNotEmpty() }?.let { ssid = it }
        f["P"]?.trim()?.takeIf { it.isNotEmpty() }?.let { pass = it }
    }

    // Sony's own QR format: W01:S:<ssid>;P:<password>;C:;M:<id>; — on the ZV-E10 the S and P fields are empty
    // on the PC-remote page (the code is only a pairing token for Sony's app), so it yields no credentials.
    if (text.startsWith("W01:", ignoreCase = true)) {
        for (part in text.split(';')) {
            val i = part.indexOf(':')
            if (i <= 0) continue
            val value = part.substring(i + 1).trim()
            if (value.isEmpty()) continue
            when (part.substring(0, i).trim().uppercase()) {
                "S" -> if (ssid == null) ssid = value
                "P" -> if (pass == null) pass = value
            }
        }
    }

    // Quoted JSON, query strings and key=value pairs: drop quotes and backslash escapes, then read the keys.
    val clean = text.replace("\\\"", "\"").replace("\\\\", "\\").replace("\"", "").replace("'", "")
    val keySsid = Regex(
        """(?i)(?:^|[^A-Za-z0-9_])(?:ssid|ssidname|ssid_name|networkname|network_name|essid|netzwerkname|s)\s*[:=]\s*([^,;&\s{}()\[\]|<>]+)""",
    )
    val keyPass = Regex(
        """(?i)(?:^|[^A-Za-z0-9_])(?:password|passwort|passphrase|passwd|pwd|psk|pass|pw|p)\s*[:=]\s*([^,;&\s{}()\[\]|<>]+)""",
    )
    if (ssid == null) keySsid.find(clean)?.groupValues?.get(1)?.let { ssid = unquote(it).trimEnd(':', '.', ',', ';') }
    if (pass == null) keyPass.find(clean)?.groupValues?.get(1)?.let { v ->
        unquote(v).let { if (plausiblePassword(it)) pass = it }
    }

    // Plain text: a DIRECT-… name and the 8-character code, wherever they stand.
    val rest = parseDirectInfo(clean)
    return DirectInfo(ssid ?: rest.ssid, pass ?: rest.password)
}
