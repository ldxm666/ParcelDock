package com.crola.pickup.standalone.cainiao

import android.util.Base64
import org.json.JSONObject
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure local implementation of Cainiao's offline TOTP station identity-code algorithm.
 *
 * When an offline seed (`finalKeyStr` + `userIndex` + `period` + `digits` + `codeType`) has
 * been cached from `native.identitycode.get[.cn]`, this generates valid 20-char `CS8...`
 * barcodes completely locally with zero network and zero background Cainiao process.
 */
object CainiaoTotpGenerator {

    private val DIGITS_POWER = intArrayOf(
        1, 10, 100, 1_000, 10_000, 100_000, 1_000_000, 10_000_000, 100_000_000,
    )

    data class OfflineSeed(
        val userIndex: Long,
        val secret: String,
        val periodSec: Long = 600L,
        val digits: Int = 6,
        val codeType: String = "B",
        val expireAtMs: Long = 0L,
    ) {
        fun isValid(nowMs: Long = System.currentTimeMillis()): Boolean {
            if (userIndex <= 0L || secret.isBlank() || periodSec <= 0L) return false
            if (digits !in 4..8) return false
            if (codeType.length != 1 || codeType[0].lowercaseChar() !in 'a'..'z') return false
            if (expireAtMs > 0L && nowMs >= expireAtMs) return false
            return true
        }

        fun toJson(): String = JSONObject().apply {
            put("userIndex", userIndex)
            put("secret", secret)
            put("periodSec", periodSec)
            put("digits", digits)
            put("codeType", codeType)
            put("expireAtMs", expireAtMs)
        }.toString()

        companion object {
            fun fromJson(raw: String?): OfflineSeed? {
                if (raw.isNullOrBlank()) return null
                return try {
                    val o = JSONObject(raw)
                    OfflineSeed(
                        userIndex = o.optLong("userIndex", 0L),
                        secret = o.optString("secret", "").trim(),
                        periodSec = o.optLong("periodSec", 600L).coerceAtLeast(30L),
                        digits = o.optInt("digits", 6),
                        codeType = o.optString("codeType", "B").trim().uppercase(Locale.ROOT).take(1).ifEmpty { "B" },
                        expireAtMs = o.optLong("expireAtMs", 0L),
                    ).takeIf { it.userIndex > 0L && it.secret.isNotEmpty() }
                } catch (_: Throwable) {
                    null
                }
            }

            /** Parses a seed from `mtop.cainiao.nbpickup.native.identitycode.get[.cn]` model JSON. */
            fun fromApiModel(model: JSONObject?, nowMs: Long = System.currentTimeMillis()): OfflineSeed? {
                if (model == null) return null
                val secret = model.optString("finalKeyStr", "").trim()
                val userIndex = model.optString("userIndex", "").trim().toLongOrNull()
                    ?: model.optLong("userIndex", 0L)
                if (secret.isEmpty() || userIndex <= 0L) return null
                val periodSec = model.optLong("identityOfflineCodeTotpPeriod", 600L).let {
                    if (it > 0L) it else 600L
                }
                val digits = model.optInt("totpTokenDigits", 6).let {
                    if (it in 4..8) it else 6
                }
                val codeType = model.optString("codeType", "B").trim().uppercase(Locale.ROOT).take(1)
                    .takeIf { it.length == 1 && it[0] in 'A'..'Z' } ?: "B"
                val expireRaw = model.optString("expireTime", "").trim().toLongOrNull()
                    ?: model.optLong("expireTime", 0L)
                val expireAtMs = when {
                    expireRaw > 1_000_000_000_000L -> expireRaw
                    expireRaw > 1_000_000_000L -> expireRaw * 1000L
                    expireRaw > 0L -> nowMs + expireRaw * 1000L
                    else -> nowMs + 7L * 24L * 3600L * 1000L
                }
                return OfflineSeed(
                    userIndex = userIndex,
                    secret = secret,
                    periodSec = periodSec,
                    digits = digits,
                    codeType = codeType,
                    expireAtMs = expireAtMs,
                )
            }
        }
    }

    data class GeneratedCode(
        val code: String,
        val windowExpireAtMs: Long,
    )

    fun generate(seed: OfflineSeed, nowMs: Long = System.currentTimeMillis()): GeneratedCode? {
        if (!seed.isValid(nowMs)) return null
        return try {
            val step = (nowMs / 1000L) / seed.periodSec
            val totpNum = calculateTotp(seed.secret, step, seed.digits)
            val totpStr = String.format(Locale.ROOT, "%0${seed.digits}d", totpNum)
            val midx = toMidx(
                idx = seed.userIndex,
                lengthOfIndex = 10,
                totp = totpStr.toLong(),
                digits = seed.digits,
                codeType = seed.codeType,
            ) ?: return null
            val windowEnd = (step + 1L) * seed.periodSec * 1000L
            val expireAt = if (seed.expireAtMs > 0L) minOf(windowEnd, seed.expireAtMs) else windowEnd
            GeneratedCode(
                code = "CS8$midx$totpStr${seed.codeType}",
                windowExpireAtMs = expireAt,
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun calculateTotp(secretBase64: String, timeStep: Long, digits: Int): Int {
        val keyBytes = Base64.decode(secretBase64, Base64.DEFAULT)
        // Exact layout from Cainiao IdentityCodeService: indices 7..1 populated, index 0 remains 0x00.
        val timeBytes = ByteArray(8)
        var t = timeStep
        var idx = 8
        while (true) {
            idx -= 1
            if (idx <= 0) break
            timeBytes[idx] = (t and 0xFFL).toByte()
            t = t ushr 8
        }
        val hexBytes = bytesToLowerHex(timeBytes).toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA1"))
        val digest = mac.doFinal(hexBytes)
        val offset = digest[digest.lastIndex].toInt() and 0x0F
        var truncated = 0L
        for (i in 0..3) {
            truncated = (truncated shl 8) or (digest[offset + i].toInt() and 0xFF).toLong()
        }
        val binary = truncated and 0x7FFFFFFFL
        val mod = DIGITS_POWER[digits].toLong()
        return (binary % mod).toInt()
    }

    private fun toMidx(
        idx: Long,
        lengthOfIndex: Int,
        totp: Long,
        digits: Int,
        codeType: String,
    ): String? {
        if (codeType.length != 1) return leftPadZero(idx, lengthOfIndex)
        val c = codeType[0].lowercaseChar()
        if (c !in 'a'..'z' || totp.toString().length > digits) {
            return leftPadZero(idx, lengthOfIndex)
        }
        val k = (c - 'a' + 1).toLong()
        val kt = k * totp

        var v = idx + kt
        if (v.toString().length > lengthOfIndex) return null
        v = swapAll(v, lengthOfIndex) + totp
        if (v.toString().length > lengthOfIndex) return null
        v = swapAll(v, lengthOfIndex) + kt
        if (v.toString().length > lengthOfIndex) return null
        v = swapAll(v, lengthOfIndex) + totp
        if (v.toString().length > lengthOfIndex) return null
        v = swapAll(v, lengthOfIndex)
        return leftPadZero(v, lengthOfIndex)
    }

    private fun swapAll(num: Long, len: Int): Long {
        var v = swapPos(num, len, 1, 9)
        v = swapPos(v, len, 2, 8)
        v = swapPos(v, len, 3, 7)
        v = swapPos(v, len, 4, 6)
        return v
    }

    private fun swapPos(num: Long, len: Int, posA: Int, posB: Int): Long {
        if (posA < 0 || posB < 0 || posA >= len || posB >= len) return num
        val sb = StringBuilder(leftPadZero(num, len))
        val a = sb[posA]
        sb.setCharAt(posA, sb[posB])
        sb.setCharAt(posB, a)
        return sb.toString().toLong()
    }

    private fun leftPadZero(num: Long, width: Int): String {
        val s = num.toString()
        if (s.length >= width) return s
        val sb = StringBuilder(width)
        repeat(width - s.length) { sb.append('0') }
        sb.append(s)
        return sb.toString()
    }

    private fun bytesToLowerHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if (v < 0x10) sb.append('0')
            sb.append(Integer.toHexString(v))
        }
        return sb.toString().lowercase(Locale.ROOT)
    }
}
