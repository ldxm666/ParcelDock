package com.crola.pickup

import com.crola.pickup.capture.StationBarcodeReader
import com.crola.pickup.model.CainiaoStationCode as Station
import com.crola.pickup.model.ModuleConfig
import com.crola.pickup.standalone.cainiao.CainiaoOutbound
import com.crola.pickup.ui.barcode.Code128B
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.oned.Code128Reader
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Synthetic values only. Nothing here depends on a phone or on a live login. */
class StationCodeTest {
    private val now = 1_800_000_000_000L
    private val online = "CS10" + "0".repeat(15) + "B"
    private val app = "CS80" + "0".repeat(15) + "A"
    private val legacy = "CS20" + "0".repeat(15) + "C"
    private val current = ModuleConfig(
        cainiaoIdentityCode = online, cainiaoIdentityExpireAt = now + 120_000,
        cainiaoIdentityUid = "test", cainiaoIdentitySource = "h5_guoguo",
    )

    @Test fun acceptsCurrentGuoguoCodeWithoutChangingPayload() {
        val model = JSONObject().put("identityCode", online).put("expireTime", 120)
        val res = CainiaoOutbound.parseModel(model, "h5_guoguo", now)
        assertTrue(res.ok)
        assertEquals(online, res.code)
        assertEquals(now + 120_000, res.expireAtMs)
        assertEquals(online, Station.select(current, "test", now)?.code)
    }

    @Test fun successWithOnlyCertificationFlagsIsNotAnIdentityCode() {
        val metadata = JSONObject().put("certificated", true)
        assertFalse(CainiaoOutbound.parseModel(metadata, "broker", now).ok)
        assertFalse(CainiaoOutbound.parseModel(null, "h5_station", now).ok)
        assertFalse(CainiaoOutbound.parseModel(metadata.put("identityCode", JSONObject.NULL), "broker", now).ok)
    }

    @Test fun neverShowLegacyMiniProgramCacheOrGeneratedFallback() {
        for (source in listOf("", "h5_mini_app", "offline_totp", "screen_ocr")) {
            assertNull(Station.select(current.copy(cainiaoIdentitySource = source), null, now))
        }
        assertNull(Station.select(current.copy(cainiaoIdentityCode = legacy), null, now))
        assertFalse(Station.accepts(legacy, "hook_passive"))
    }

    @Test fun strictShapeAvoidsSilentBarcodeChanges() {
        listOf("null", "", online + "x", online.dropLast(1), "dd" + "0".repeat(18),
            online.dropLast(1) + "？", online.dropLast(1) + " ").forEach {
            assertFalse(Station.isWellFormed(it))
        }
    }

    @Test fun rejectedMiniAppCodeCannotBeRestoredAsManualOverride() {
        assertFalse(Station.acceptsManual(legacy))
        assertEquals(online, Station.select(current.copy(cainiaoCustomOutbound = legacy,
            cainiaoCustomUid = "test", cainiaoCustomExpireAt = now + 60_000), "test", now)?.code)
        assertTrue(Station.acceptsManual(app))
    }

    @Test fun boundsRelativeAndAbsoluteExpiry() {
        assertEquals(now + 9_000, Station.expiration(9, now))
        assertEquals(now + 90_000, Station.expiration("90000", now))
        assertEquals(now + 90_000, Station.expiration(now / 1_000 + 90, now))
        assertEquals(now + 90_000, Station.expiration(now + 90_000, now))
        assertEquals(now + 1_800_000, Station.expiration(now + 99_000_000, now))
        for (invalid in listOf(null, "null", "", -1, 0, now - 1, now, Long.MAX_VALUE)) {
            assertEquals(0L, Station.expiration(invalid, now))
        }
    }

    @Test fun expiryHidesBarcodeEvenIfRenewalFails() {
        assertNotNull(Station.select(current, "test", now + 119_999))
        assertNull(Station.select(current, "test", now + 120_000))
        assertNull(Station.select(current.copy(cainiaoIdentityExpireAt = 0), null, now))
        assertFalse(CainiaoOutbound.parseModel(JSONObject().put("identityCode", app), "broker", now).ok)
    }

    @Test fun switchingOrDeletingAccountCannotReuseCode() {
        assertNull(Station.select(current, "second", now))
        assertNull(Station.select(current.copy(cainiaoIdentityUid = ""), null, now))
        val unscoped = current.copy(cainiaoIdentitySource = "broker", cainiaoIdentityUid = "", cainiaoIdentityCode = app)
        assertNull(Station.select(unscoped, "test", now))
        assertEquals(app, Station.select(unscoped, null, now)?.code)
    }

    @Test fun manualCodeCannotPinAnOldCodeForever() {
        val cfg = current.copy(cainiaoCustomOutbound = app, cainiaoCustomUid = "test", cainiaoCustomExpireAt = now + 20_000)
        assertEquals(app, Station.select(cfg, "test", now)?.code)
        assertEquals(online, Station.select(cfg, "test", now + 20_000)?.code)
        assertNull(Station.select(cfg, "other", now))
        assertEquals(online, Station.select(cfg.copy(cainiaoCustomExpireAt = 0), "test", now)?.code)
    }

    @Test fun screenImportSurvivesOnlineRefreshButStaysOutOfIndividualAccounts() {
        val cfg = current.copy(cainiaoScreenCode = app, cainiaoScreenExpireAt = now + 30_000)
        assertEquals(app, Station.select(cfg, null, now)?.code)
        assertEquals(online, Station.select(cfg, "test", now)?.code)
        assertNull(Station.select(cfg, "other", now))
        assertEquals(online, Station.select(cfg, null, now + 30_000)?.code)
        assertEquals(online, Station.select(cfg.copy(cainiaoScreenExpireAt = now + 120_001), null, now)?.code)
        assertNull(Station.select(current.copy(cainiaoIdentityCode = app,
            cainiaoIdentitySource = "screen_barcode"), "test", now))
    }

    @Test fun code128RoundTripsAndCaptureOnlyImportsTheStationBarcode() {
        for (raw in listOf(app, online, legacy, "dd" + "0".repeat(27))) {
            val modules = Code128B.modules(raw)
            for (scale in listOf(2, 3, 4)) {
                val width = (modules.size + 24) * scale
                val pixels = IntArray(width * 86) {
                    if (modules.getOrNull((it % width) / scale - 12) == 1) 0xFF000000.toInt() else -1
                }
                val image = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(width, 86, pixels)))
                assertEquals(raw, Code128Reader().decode(image).text)
                assertEquals(if (raw == app) app else null, StationBarcodeReader.read(width, 86, pixels))
            }
        }
        assertNull(StationBarcodeReader.read(300, 100, IntArray(30_000) { -1 }))
    }
}
