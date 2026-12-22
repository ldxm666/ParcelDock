package com.crola.pickup.core

/**
 * Phone-tail extraction that only accepts real mobile numbers (or masked mobiles such as
 * "138****0000"). Courier hotlines like 95546 (韵达) / 95554 (圆通) / 400-xxx must never be
 * mistaken for a personal phone tail.
 */
object PhoneTail {
    fun tail(raw: String): String {
        val d = raw.filter { it.isDigit() }
        if (d.length < 4) return ""
        val masked = raw.contains('*')
        if (d.length == 11 && d.startsWith("1")) return d.takeLast(4)
        if (masked) return d.takeLast(4)
        // Service hotlines / short codes are not personal mobile numbers.
        if (d.startsWith("95") || d.startsWith("400") || d.startsWith("800") || d.startsWith("1118")) return ""
        if (d.length == 11 && d.startsWith("1")) return d.takeLast(4)
        return ""
    }
}
