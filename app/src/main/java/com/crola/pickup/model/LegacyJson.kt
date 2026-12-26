package com.crola.pickup.model

import org.json.JSONObject

internal object LegacyJson {
    fun read(raw: String): JSONObject? {
        if (!raw.startsWith('{')) return null
        return runCatching { JSONObject(raw) }.getOrNull() ?: recoverPrefix(raw)
    }

    /** Older rows are cut at 3000/8000 chars. Keep complete fields in their original
     * objects only. Never combine keys from unrelated nested objects. */
    private fun recoverPrefix(raw: String): JSONObject? {
        if (raw.length > 65536) return null
        val closers = StringBuilder()
        var quoted = false
        var escaped = false
        var end = -1
        var depth = 0
        for ((index, ch) in raw.withIndex()) {
            if (quoted) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') quoted = false
                continue
            }
            when (ch) {
                '"' -> quoted = true
                '{', '[' -> {
                    if (closers.length >= 48) return null
                    closers.append(if (ch == '{') '}' else ']')
                }
                '}', ']' -> {
                    if (closers.lastOrNull() != ch) return null
                    closers.deleteCharAt(closers.lastIndex)
                    if (closers.isEmpty()) return null
                    end = index + 1
                    depth = closers.length
                }
                ',' -> {
                    end = index
                    depth = closers.length
                }
            }
        }
        if (end <= 0 || depth == 0 || depth > closers.length) return null
        val restored = raw.substring(0, end) + closers.substring(0, depth).reversed()
        return runCatching { JSONObject(restored) }.getOrNull()
    }
}
