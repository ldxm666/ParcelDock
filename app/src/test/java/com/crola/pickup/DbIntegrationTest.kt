package com.crola.pickup

import com.crola.pickup.store.PickupDb
import com.crola.pickup.model.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DbIntegrationTest {
    private lateinit var db: PickupDb
    private val now = System.currentTimeMillis()
    private val p = Parcel("first", Apps.PDD, "A", "mock", "", trackingNo="ST000000123456", status="派送中", updatedAt=now)
    private val withCode = p.copy(key="second", pickupCode="11-1-2345", status="待取件")

    @Before fun prepare() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.deleteDatabase(PickupDb.NAME)
        db = PickupDb(ctx)
    }
    @After fun finish() { db.close() }

    @Test fun lateDataAndDuplicates() {
        db.upsertParcels(listOf(withCode.copy(trackingNo="")))
        db.upsertParcels(listOf(withCode, p, withCode))
        val row = db.parcels().single()
        assertEquals(withCode.pickupCode, row.pickupCode)
        assertEquals(p.trackingNo, row.trackingNo)
        assertEquals("待取件", row.status)
    }
    @Test fun splitOrdersAndSeparateAccounts() {
        val b = withCode.copy(trackingNo="ST000000123457")
        val c = withCode.copy(accountUid="B")
        db.upsertParcels(listOf(withCode, b, c, b, c))
        assertEquals(3, db.parcels().size)
        assertEquals(2, db.parcels("A").size)
        assertEquals(1, db.parcels("B").size)
        db.upsertParcels(listOf(withCode.copy(key="no-track",trackingNo="")))
        assertEquals(2, db.parcels("A").count { it.trackingNo.isNotEmpty() })
    }
    @Test fun ocrAndSync() {
        db.upsertScreenParcels(listOf(withCode.copy(app=Apps.SCREEN)))
        db.upsertParcels(listOf(p))
        val row = db.parcels().single()
        assertEquals(withCode.pickupCode, row.pickupCode)
        assertEquals(Apps.PDD, row.app)
        db.upsertScreenParcels(listOf(withCode.copy(key="diff",app=Apps.SCREEN,trackingNo="ST000000123457")))
        assertEquals(2, db.parcels().size)
    }
    @Test fun codeStorageAndLogout() {
        val cs = "CS10" + "0".repeat(15) + "B"
        val until = now + 60_000L
        db.upsertAccount(Apps.CAINIAO,"A","test","",now)
        db.upsertCredential(Apps.CAINIAO,"A","synthetic","test",now)
        assertTrue(db.saveCainiaoCode(cs,until,"h5_guoguo","A"))
        assertFalse(db.saveCainiaoCode(cs,until,"h5_guoguo","B"))
        assertFalse(db.saveCainiaoCode(cs,now-1,"h5_guoguo","A"))
        assertEquals(cs, CainiaoStationCode.select(db.config(),"A",now)?.code)
        db.deleteAccount(Apps.CAINIAO,"A")
        assertNull(CainiaoStationCode.select(db.config(),null,now))
        assertFalse(db.saveCainiaoCode(cs,until,"h5_guoguo","A"))
    }

    @Test fun screenOverrideAndOnlineRefreshHaveIndependentLifetimes() {
        val online = "CS10" + "0".repeat(15) + "B"
        val screen = "CS80" + "0".repeat(15) + "A"
        val manual = "CS80" + "0".repeat(15) + "C"
        db.upsertAccount(Apps.CAINIAO, "A", "test", "", now)
        db.upsertCredential(Apps.CAINIAO, "A", "synthetic", "test", now)
        assertTrue(db.saveCainiaoCode(screen, now + 30_000, "screen_barcode"))
        assertTrue(db.saveCainiaoCode(online, now + 90_000, "h5_guoguo", "A"))
        assertTrue(db.saveCainiaoCode(manual, now + 20_000, "manual", "A"))
        assertEquals(manual, CainiaoStationCode.select(db.config(), null, now)?.code)
        assertTrue(db.saveCainiaoCode("", now, "manual"))
        assertEquals(screen, CainiaoStationCode.select(db.config(), null, now)?.code)
        assertEquals(online, CainiaoStationCode.select(db.config(), "A", now)?.code)
        assertEquals(online, CainiaoStationCode.select(db.config(), null, now + 30_000)?.code)
        assertNull(CainiaoStationCode.select(db.config(), null, now + 90_000))
        db.clearAll()
        assertNull(CainiaoStationCode.select(db.config(), null, now))
    }

    @Test fun rejectedSourcesNeverReplaceAnActiveCode() {
        val current = "CS80" + "0".repeat(15) + "A"
        val old = "CS20" + "0".repeat(15) + "C"
        assertTrue(db.saveCainiaoCode(current, now + 60_000, "broker"))
        for (source in listOf("manual", "h5_mini_app", "broker", "hook_passive", "screen_barcode")) {
            assertFalse(db.saveCainiaoCode(old, now + 60_000, source))
        }
        assertFalse(db.saveCainiaoCode(current, now + 600_000, "screen_barcode"))
        assertEquals(current, CainiaoStationCode.select(db.config(), null, now)?.code)
    }

    @Test fun readingSameBarsNeverRestartsTheTimer() {
        val first = "CS80" + "0".repeat(15) + "A"
        val next = "CS80" + "0".repeat(15) + "B"
        assertTrue(db.saveCainiaoCode(first, now + 30_000, "screen_barcode"))
        assertTrue(db.saveCainiaoCode(first, now + 75_000, "screen_barcode"))
        assertEquals(now + 30_000, CainiaoStationCode.screen(db.config(), now)?.until)
        db.setConfig("cainiao_screen_expire_at", (now - 1).toString())
        assertFalse(db.saveCainiaoCode(first, now + 90_000, "screen_barcode"))
        assertNull(CainiaoStationCode.screen(db.config(), now))
        assertTrue(db.saveCainiaoCode(next, now + 90_000, "screen_barcode"))
        assertEquals(next, CainiaoStationCode.screen(db.config(), now)?.code)
    }
}
