package dev.ashigaru

import java.io.ByteArrayOutputStream

internal data class TestProp(
    val code: Int, val typ: Int, val getset: Int, val enabled: Int, val value: Long,
    val choices: List<Long> = emptyList(),
    val range: Triple<Long, Long, Long>? = null,
)

/** Builds a property list in the camera's layout (same as dump() in src/sony.rs). */
internal fun testDump(props: List<TestProp>): ByteArray {
    val out = ByteArrayOutputStream()
    fun u8(v: Int) = out.write(v and 0xFF)
    fun u16(v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
    }
    fun u32(v: Long) {
        repeat(4) { out.write(((v shr (8 * it)) and 0xFF).toInt()) }
    }
    fun value(typ: Int, v: Long) {
        val n = if (typ in 1..8) 1 shl ((typ - 1) / 2) else 4
        repeat(n) { out.write(((v shr (8 * it)) and 0xFF).toInt()) }
    }
    u32(props.size.toLong())
    u32(0)
    for (p in props) {
        u16(p.code)
        u16(p.typ)
        u8(p.getset)
        u8(p.enabled)
        value(p.typ, p.value)
        value(p.typ, p.value)
        if (p.range != null) {
            u8(1)
            value(p.typ, p.range.first)
            value(p.typ, p.range.second)
            value(p.typ, p.range.third)
        } else {
            u8(2)
            repeat(2) {
                u16(p.choices.size)
                p.choices.forEach { value(p.typ, it) }
            }
        }
    }
    return out.toByteArray()
}
