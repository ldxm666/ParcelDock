package com.crola.pickup

import com.crola.pickup.core.ImportPolicy
import com.crola.pickup.core.ImportPolicy.Step
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.service.ParcelImport
import com.crola.pickup.store.ParcelTime
import com.crola.pickup.store.PickupDb
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ImportPolicyTest {
    private val now = System.currentTimeMillis()
    private val tn = "TEST12345678901"
    private val order = Parcel("pdd:test", Apps.PDD, "u", "", "", trackingNo = tn,
        status = "待取件", updatedAt = now, phoneTail = "1234")
    private val card = order.copy(app = Apps.CAINIAO, key = "station", accountUid = "c")
    private fun candidate(vararg rows: Parcel) = ImportPolicy.unique(rows.toList(), tn, now)
    private fun decision(vararg labels: String) = ImportPolicy.decide(tn, labels.toList(), false)

    @Test fun autoAddIsOptInAndDoesNotChangeAutomaticSync() {
        val app = RuntimeEnvironment.getApplication()
        assertFalse(ParcelImport.enabled(app))
        ParcelImport.setEnabled(app, true)
        assertTrue(ParcelImport.enabled(app))
        ParcelImport.setEnabled(app, false)
        assertFalse(ParcelImport.enabled(app))
    }

    @Test fun explicitActivePddOnly() {
        assertEquals(order, candidate(order))
        for (row in listOf(card, order.copy(app = Apps.JD), order.copy(pickupCode = "01-0088"),
            order.copy(accountUid = ""), order.copy(updatedAt = now - ParcelTime.MAX_AGE_MS - 1),
            order.copy(updatedAt = now + 100_000L), order.copy(trackingNo = "12345678"),
            order.copy(trackingNo = "TEST***001"), order.copy(status = "已签收"),
            order.copy(status = "已送达"), order.copy(status = "待签收"), order.copy(status = "运输中"),
            order.copy(status = "已取件"), order.copy(raw = """{"traces":[{"status":"OUT_CABINET","info":"代收点"}]}"""))) {
            assertFalse(row.toString(), ImportPolicy.eligible(row, now))
        }
    }

    @Test fun prohibitDuplicateOrdersAndObsoleteOrConflictingSources() {
        assertNull(candidate(order, order.copy(key = "second", accountUid = "another")))
        assertNull(candidate(order, card.copy(status = "已签收")))
        assertNull(candidate(order, card.copy(pickupCode = "01-1234")))
        assertNull(candidate(order, card.copy(phoneTail = "4321")))
        assertEquals(order, candidate(order, card))
        assertEquals(order, candidate(order, card.copy(trackingNo = "OTHER12345678901", pickupCode = "01-1234")))
    }

    @Test fun exactDisplayedNumberAndOneExplicitAddAreRequired() {
        assertEquals(Step.WAIT, decision("添加包裹"))
        assertEquals(Step.WAIT, decision("尾号8901", "添加包裹"))
        assertEquals(Step.OPEN_RESULT, decision(tn))
        assertEquals(Step.WAIT, ImportPolicy.decide(tn, listOf(tn), true))
        assertEquals(Step.REQUEST_ADD, decision(tn, "添加包裹"))
        assertEquals(Step.REQUEST_ADD, decision("快递单号：$tn", "加入包裹列表"))
        assertEquals(Step.ALREADY_PRESENT, decision(tn, "已加入包裹列表"))
        assertEquals(Step.STOP, decision(tn, "添加包裹", "加入包裹列表"))
        assertEquals(Step.STOP, decision(tn, "单号：OTHER12345678901", "添加包裹"))
        assertEquals(Step.STOP, decision(tn, "OTHER12345678901", "添加包裹"))
    }

    @Test fun requireALabelAndOneExactVisibleWaybillBeforeAcceptingACode() {
        assertEquals(Step.HAS_CODE, decision(tn, "取件码：01-088", "添加包裹"))
        assertEquals(Step.STOP, decision(tn, "取件码：01-088", "取件码：02-202"))
        assertEquals(Step.STOP, decision(tn, "取件码：01-088", "已取走"))
        assertEquals(Step.STOP, decision(tn, "取件码：01-088", "登录验证码"))
        assertNotEquals(Step.HAS_CODE, decision("取件码：01-088"))
        assertNotEquals(Step.HAS_CODE, decision(tn, "出库码：01-088"))
        assertNotEquals(Step.HAS_CODE, decision(tn, "取件码：" + tn))
        assertNotEquals(Step.HAS_CODE, decision(tn, "取件码：01-088 或 02-202"))
        assertNotEquals(Step.HAS_CODE, decision(tn, "01-088"))
    }

    @Test fun visibleCodeSavesOnlyToAnUnchangedUnambiguousWaitingOrder() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(PickupDb.NAME)
        PickupDb(app).use { db ->
            db.upsertParcels(listOf(order))
            assertFalse(db.saveVisiblePickup(order.copy(accountUid = "other"), "01-2058"))
            assertFalse(db.saveVisiblePickup(order.copy(trackingNo = "OTHER12345678901"), "01-2058"))
            assertFalse(db.saveVisiblePickup(order, ""))
            assertFalse(db.saveVisiblePickup(order, tn))
            assertTrue(db.saveVisiblePickup(order, "01-2058"))
            assertFalse(db.saveVisiblePickup(order, "01-3064"))
            assertEquals("01-2058", db.parcels().single().pickupCode)
            db.dismissParcel(order.key)
            assertFalse(db.saveVisiblePickup(order, "01-3064"))
        }
    }

    @Test fun stopOnChallengesAndSignOff() {
        for (label in listOf("请先登录继续", "输入验证码", "安全验证", "确认收货", "已取件", "已出柜")) {
            assertEquals(Step.STOP, decision(tn, "添加包裹", label))
        }
    }

    @Test fun recheckImmediatelyBeforeApprovalCancelsWhenCodeArrivesOrOrderIsDeleted() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(PickupDb.NAME)
        PickupDb(app).use { db ->
            db.upsertParcels(listOf(order))
            assertTrue(ParcelImport.current(db, order, true))
            assertFalse(ParcelImport.current(db, order.copy(accountUid = "other"), false))
            db.setConfig("auto_fetch", "0")
            assertFalse(ParcelImport.current(db, order, true))
            assertTrue(ParcelImport.current(db, order, false))
            assertTrue(db.confirmNotice(order.key, tn, "02-503"))
            assertFalse(ParcelImport.current(db, order, false))
            val second = order.copy(key = "pdd:second", trackingNo = "TEST12345678902")
            db.upsertParcels(listOf(second))
            assertTrue(ParcelImport.current(db, second, false))
            db.dismissParcel(second.key)
            assertFalse(ParcelImport.current(db, second, false))
        }
    }
}
