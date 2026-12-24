package com.crola.pickup

import com.crola.pickup.capture.StationBarcodeReader
import com.crola.pickup.core.JsonScan
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.hook.DeviceProfile
import com.crola.pickup.model.Apps
import com.crola.pickup.model.CainiaoStationCode
import com.crola.pickup.model.ModuleConfig
import com.crola.pickup.standalone.cainiao.CainiaoTotpGenerator
import com.crola.pickup.standalone.pdd.PddStandalone
import com.crola.pickup.ui.barcode.Code128B
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.oned.Code128Reader
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Unit tests for v1.0.3 station barcode & PDD Hook-first reliability fixes:
 *  - Code 128 Auto (Subsets B + C) compactness & integer-pixel-snapped Canvas layout ZXing round-trip
 *  - Cainiao TOTP exact algorithm across all slots A..F & codeTypeVerified safety guard
 *  - Legacy unverified local_totp seed hiding in CainiaoStationCode.select()
 *  - PDD Hook-first credential priority & disabled Build spoofing inside real PDD App
 *  - Expanded pickup-code extraction (CabinetSendInfo verify_code, sign_code_info, traces, spaced codes)
 *
 * Uses strictly synthetic demo fixtures (zero real user data or secrets).
 */
class V103StationAndPddHookTest {

    // Deterministic synthetic 20-byte key (UTF-8 "PARCELDOCK_DEMO_KEY!") — never a real secret.
    private val demoSecretB64 = Base64.getEncoder()
        .encodeToString("PARCELDOCK_DEMO_KEY!".toByteArray(Charsets.UTF_8))
    private val demoNowMs = 1_800_000_000_000L // step = 1_800_000_000 / 600 = 3_000_000

    @Test
    fun code128AutoUsesSubsetCAndPacksStationBarcodesTightly() {
        val cainiao = "CS80123456789012345F" // 20 chars: 3 alpha/digit + 16 digits + 1 alpha
        val pdd = "dd202612241234567890123456789" // 29 chars: 2 alpha + 27 digits

        val cnMods = Code128B.modules(cainiao)
        val pddMods = Code128B.modules(pdd)

        // Subset-B-only would be (20 + 3)*11 + 2 = 255 modules for Cainiao, (29 + 3)*11 + 2 = 354 for PDD.
        // Optimal B+C must shrink Cainiao to <= 190 modules and PDD to <= 235 modules.
        assertTrue("Cainiao Code128 Auto must shrink <= 190 modules (was ${cnMods.size})", cnMods.size <= 190)
        assertTrue("PDD Code128 Auto must shrink <= 235 modules (was ${pddMods.size})", pddMods.size <= 235)

        // Pure even-length numeric string starts directly in Subset C.
        val pureNumSymbols = Code128B.encodeSymbols("123456789012")
        assertEquals(Code128B.START_C, pureNumSymbols.first())
        assertEquals(Code128B.STOP, pureNumSymbols.last())
        assertEquals(9, pureNumSymbols.size) // StartC + 6 pairs + checksum + Stop
    }

    @Test
    fun pixelSnappedCode128RasterDecodesCleanlyAcrossPhoneWidths() {
        val payloads = listOf(
            "CS80123456789012345F",
            "CS80000000000000000A",
            "CS10987654321098765B",
            "dd202612241234567890123456789",
            "YT0000000000001",
            "12-3-4567",
            "0123456789",
            "A1B2C3D4E5",
        )
        // Include odd/fractional widths matching real Compose containers on 1080p / 1440p phones.
        val widths = listOf(620, 720, 887, 960, 1000, 1080, 1137, 1440)
        val reader = Code128Reader()

        for (payload in payloads) {
            val modules = Code128B.modules(payload)
            for (w in widths) {
                val layout = Code128B.computePixelLayout(w.toFloat(), modules.size)
                assertTrue("Width $w must integer-snap for $payload", layout.integerSnapped)
                assertTrue("modulePx >= 2px at width $w for $payload", layout.modulePx >= 2f)
                val modPx = layout.modulePx.toInt()
                val startX = layout.startXPx.toInt()
                val height = 100
                val pixels = IntArray(w * height) { 0xFFFFFFFF.toInt() }
                for (mIdx in modules.indices) {
                    if (modules[mIdx] == 1) {
                        val x0 = startX + mIdx * modPx
                        for (y in 0 until height) {
                            val row = y * w
                            for (dx in 0 until modPx) {
                                val x = x0 + dx
                                if (x in 0 until w) pixels[row + x] = 0xFF000000.toInt()
                            }
                        }
                    }
                }
                val bmp = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, height, pixels)))
                assertEquals(
                    "ZXing decode failed for $payload at width=$w (modPx=$modPx)",
                    payload,
                    reader.decode(bmp).text,
                )
                if (payload.startsWith("CS8")) {
                    assertEquals(payload, StationBarcodeReader.read(w, height, pixels))
                }
            }
        }
    }

    @Test
    fun cainiaoTotpGeneratesDistinctValidCodesForSlotsAThroughF() {
        val seenCodes = HashSet<String>()
        val seenMidx = HashSet<String>()
        for (slot in listOf("A", "B", "C", "D", "E", "F")) {
            val seed = CainiaoTotpGenerator.OfflineSeed(
                userIndex = 123_456_789L,
                secret = demoSecretB64,
                periodSec = 600L,
                digits = 6,
                codeType = slot,
                expireAtMs = demoNowMs + 86_400_000L,
                codeTypeVerified = true,
            )
            assertTrue(seed.isStationUsable(demoNowMs))
            val gen = CainiaoTotpGenerator.generate(seed, demoNowMs)
            assertNotNull("Slot $slot must generate a code", gen)
            val code = gen!!.code
            assertEquals(20, code.length)
            assertTrue("Must start with CS8: $code", code.startsWith("CS8"))
            assertTrue("Must end with slot $slot: $code", code.endsWith(slot))
            assertTrue(CainiaoStationCode.accepts(code, CainiaoStationCode.SOURCE_LOCAL_TOTP))
            assertEquals(demoNowMs + 600_000L, gen.windowExpireAtMs)

            // Same secret + step -> same 6-digit TOTP, but DIFFERENT scrambled midx per slot!
            val midx = code.substring(3, 13)
            seenCodes.add(code)
            seenMidx.add(midx)
        }
        assertEquals("Each slot A..F must produce a distinct station barcode", 6, seenCodes.size)
        assertEquals("Each slot A..F must scramble userIndex into a distinct midx", 6, seenMidx.size)

        // Next TOTP window (now + 600s) must roll to a new code.
        val seedF = CainiaoTotpGenerator.OfflineSeed(
            userIndex = 123_456_789L,
            secret = demoSecretB64,
            periodSec = 600L,
            digits = 6,
            codeType = "F",
            expireAtMs = demoNowMs + 86_400_000L,
            codeTypeVerified = true,
        )
        val c1 = CainiaoTotpGenerator.generate(seedF, demoNowMs)!!.code
        val c2 = CainiaoTotpGenerator.generate(seedF, demoNowMs + 600_000L)!!.code
        assertNotEquals(c1, c2)

        // Independent reference check against Cainiao v8.11.1207 IdentityCodeService algorithm:
        // verifies timeBytes[0]=0 big-endian 7-byte layout, lowercase hex HMAC-SHA1 input,
        // and toMidx 4-round swap(1,9)(2,8)(3,7)(4,6) across all slots A..F and small userIndex.
        fun referenceBuild(userIndex: Long, secretB64: String, nowMs: Long, slot: String): String {
            val step = (nowMs / 1000L) / 600L
            val bArr = ByteArray(8)
            var t = step
            var idx = 8
            while (true) {
                idx--
                if (idx <= 0) break
                bArr[idx] = (t and 0xFFL).toByte()
                t = t ushr 8
            }
            val hex = bArr.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            val mac = javax.crypto.Mac.getInstance("HmacSHA1")
            mac.init(javax.crypto.spec.SecretKeySpec(Base64.getDecoder().decode(secretB64), "HmacSHA1"))
            val digest = mac.doFinal(hex.toByteArray(Charsets.UTF_8))
            val off = digest.last().toInt() and 0x0F
            var raw = 0L
            for (i in 0..3) raw = (raw shl 8) or (digest[off + i].toInt() and 0xFF).toLong()
            val totp = ((raw and 0x7FFFFFFFL) % 1_000_000L).toInt()
            val totpStr = "%06d".format(totp)
            fun pad10(v: Long) = v.toString().padStart(10, '0')
            fun swap10(v: Long): Long {
                val cs = pad10(v).toCharArray()
                for ((a, b) in listOf(1 to 9, 2 to 8, 3 to 7, 4 to 6)) {
                    val tmp = cs[a]; cs[a] = cs[b]; cs[b] = tmp
                }
                return String(cs).toLong()
            }
            val k = (slot.lowercase()[0] - 'a' + 1).toLong()
            val kt = k * totp.toLong()
            val m1 = userIndex + kt
            val m2 = swap10(m1) + totp.toLong()
            val m3 = swap10(m2) + kt
            val m4 = swap10(m3) + totp.toLong()
            return "CS8${pad10(swap10(m4))}$totpStr$slot"
        }

        for (uid in listOf(1024L, 123_456_789L, 900_001_234L)) {
            for (slot in listOf("A", "B", "C", "D", "E", "F")) {
                val s = CainiaoTotpGenerator.OfflineSeed(
                    userIndex = uid,
                    secret = demoSecretB64,
                    periodSec = 600L,
                    digits = 6,
                    codeType = slot,
                    expireAtMs = demoNowMs + 86_400_000L,
                    codeTypeVerified = true,
                )
                assertEquals(
                    referenceBuild(uid, demoSecretB64, demoNowMs, slot),
                    CainiaoTotpGenerator.generate(s, demoNowMs)!!.code,
                )
            }
        }
    }

    @Test
    fun cainiaoOfflineSeedRequiresVerifiedCodeTypeAndRejectsLegacyUnverifiedCache() {
        // API model without codeType (how Cainiao's MTOP response arrives without request pairing)
        val apiModelNoType = JSONObject()
            .put("userIndex", "123456789")
            .put("finalKeyStr", demoSecretB64)
            .put("identityOfflineCodeTotpPeriod", 600)
            .put("totpTokenDigits", 6)
            .put("expireTime", demoNowMs + 86_400_000L)

        val unverified = CainiaoTotpGenerator.OfflineSeed.fromApiModel(apiModelNoType, demoNowMs)
        assertNotNull(unverified)
        assertFalse("Missing codeType must NOT mark seed verified", unverified!!.codeTypeVerified)
        assertFalse("Unverified seed must NOT be station-usable", unverified.isStationUsable(demoNowMs))

        // Pairing explicit request codeType="F" marks seed verified and station-usable
        val verified = CainiaoTotpGenerator.OfflineSeed.fromApiModel(
            apiModelNoType,
            demoNowMs,
            explicitCodeType = "f",
        )
        assertNotNull(verified)
        assertEquals("F", verified!!.codeType)
        assertTrue(verified.codeTypeVerified)
        assertTrue(verified.isStationUsable(demoNowMs))

        // JSON serialization round-trip preserves codeTypeVerified
        val roundTripped = CainiaoTotpGenerator.OfflineSeed.fromJson(verified.toJson())
        assertEquals(verified, roundTripped)

        // Legacy JSON stored before v1.0.3 (no codeTypeVerified key) defaults to false
        val legacyJson = """{"userIndex":123456789,"secret":"$demoSecretB64","periodSec":600,"digits":6,"codeType":"B","expireAtMs":${demoNowMs + 86_400_000L}}"""
        val legacySeed = CainiaoTotpGenerator.OfflineSeed.fromJson(legacyJson)
        assertNotNull(legacySeed)
        assertFalse(legacySeed!!.isStationUsable(demoNowMs))

        // CainiaoStationCode.select() hides cached local_totp if seed JSON lacks codeTypeVerified=true
        val validCode = CainiaoTotpGenerator.generate(verified, demoNowMs)!!.code
        val baseCfg = ModuleConfig(
            cainiaoIdentityCode = validCode,
            cainiaoIdentityExpireAt = demoNowMs + 300_000L,
            cainiaoIdentityUid = "demo_uid",
            cainiaoIdentitySource = CainiaoStationCode.SOURCE_LOCAL_TOTP,
            cainiaoTotpSeedUid = "demo_uid",
        )
        assertNull(
            "Unverified legacy seed must be hidden by CainiaoStationCode.select",
            CainiaoStationCode.select(baseCfg.copy(cainiaoTotpSeed = legacyJson), "demo_uid", demoNowMs),
        )
        assertEquals(
            validCode,
            CainiaoStationCode.select(baseCfg.copy(cainiaoTotpSeed = verified.toJson()), "demo_uid", demoNowMs)?.code,
        )
    }

    @Test
    fun pddHookFirstPrioritizesAppTokenOverH5AndDisablesBuildSpoofing() {
        assertFalse("DeviceProfile Build spoofing must be disabled inside PDD App", DeviceProfile.SPOOF_ENABLED)
        assertTrue(PddStandalone.isHookAppKind("pdd_access_token"))
        assertTrue(PddStandalone.isHookAppKind("pdd_hook_token"))
        assertFalse(PddStandalone.isHookAppKind("h5"))
        assertFalse(PddStandalone.isHookAppKind("manual"))

        assertTrue(PddStandalone.kindPriority("pdd_access_token") < PddStandalone.kindPriority("manual"))
        assertTrue(PddStandalone.kindPriority("manual") < PddStandalone.kindPriority("h5"))
    }

    @Test
    fun pickupCodeExtractionCoversVerifyCodeSignCodeTracesAndSpacedFormats() {
        // Spaced Fengchao / locker codes, brackets, trailing counts
        assertEquals("84729103", ParcelFields.pickup("8472 9103"))
        assertEquals("12-3-4567", ParcelFields.pickup("取件码：12-3-4567（共2件）"))
        assertEquals("A1-2034", ParcelFields.pickup("【A1-2034】"))
        assertEquals("", ParcelFields.pickup("CS80123456789012345F"))
        assertEquals("", ParcelFields.pickup("dd202612241234567890123456789"))

        // Prose extraction
        assertEquals("84729103", ParcelFields.extractPickupFromText("快件已存入丰巢柜，开柜码：8472 9103，请及时领取"))
        assertEquals("A1-2034", ParcelFields.extractPickupFromText("已到达星光驿站，取件码为【A1-2034】"))
        assertEquals("9-2-1044", ParcelFields.extractPickupFromText("快件已代收，凭码 9-2-1044 领取"))
        assertEquals("", ParcelFields.extractPickupFromText("快件已到达驿站，凭取件码领取"))

        // PDD traces helper
        val traces = JSONArray(
            """[
              {"statusTag":"待取件","info":"快件已存入示例小区快递柜，取件码是 6543 2109"},
              {"statusTag":"派送中","info":"快递员正在派件"}
            ]""",
        )
        assertEquals("65432109", PddStandalone.extractPickupFromTraces(traces))

        // PDD NewShipping CabinetSendInfo verify_code + cabinet_address via JsonScan
        val pddVerifyJson = """
            {
              "shipping": {
                "tracking_number": "YT0000000000888",
                "shipping_name": "圆通快递",
                "cabinet_info": {
                  "verify_code": "15-4-8821",
                  "cabinet_address": "翠湖花园多多驿站"
                },
                "traces": [
                  {"statusTag": "待取件", "info": "快件已到达多多驿站"}
                ]
              }
            }
        """.trimIndent()
        val verifyFound = JsonScan.scan(Apps.PDD, pddVerifyJson).parcels.single()
        assertEquals("YT0000000000888", verifyFound.trackingNo)
        assertEquals("15-4-8821", verifyFound.pickupCode)
        assertEquals("翠湖花园多多驿站", verifyFound.stationName)

        // PDD sign_code_info fallback via JsonScan
        val pddSignJson = """
            {
              "shipping": {
                "tracking_number": "SF0000000000999",
                "shipping_name": "顺丰速运",
                "sign_code_info": {
                  "sign_code": "482910"
                },
                "traces": [
                  {"statusTag": "派送中", "info": "派送中，签收码签收"}
                ]
              }
            }
        """.trimIndent()
        val signFound = JsonScan.scan(Apps.PDD, pddSignJson).parcels.single()
        assertEquals("SF0000000000999", signFound.trackingNo)
        assertEquals("482910", signFound.pickupCode)
    }
}
