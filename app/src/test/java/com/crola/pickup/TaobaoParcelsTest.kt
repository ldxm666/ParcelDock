package com.crola.pickup

import android.content.Intent
import com.crola.pickup.core.StationMatch
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.service.AutoFetch
import com.crola.pickup.service.TaobaoParcels
import com.crola.pickup.standalone.cainiao.ParcelParser
import com.crola.pickup.store.ParcelTime
import com.crola.pickup.store.PickupDb
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class TaobaoParcelsTest {
    private val now = System.currentTimeMillis()
    private val tn = "TEST12345678901"
    private val order = Parcel("pdd:test", Apps.PDD, "local-user", "示例", "", trackingNo = tn,
        status = "待取件", updatedAt = now, phoneTail = "1234")
    private val display = order.copy(app = Apps.CAINIAO, key = "station", accountUid = "station-user")

    @Test fun onlyAnExplicitTaobaoAppLinkReceivesTheNormalizedWaybill() {
        val jump = TaobaoParcels.search(order.copy(trackingNo = tn.lowercase()), now)!!
        assertEquals(Intent.ACTION_VIEW, jump.action)
        assertEquals("com.taobao.taobao", jump.getPackage())
        assertEquals("taobao", jump.data!!.scheme)
        assertEquals("11509317", jump.data!!.getQueryParameter("_ariver_appid"))
        assertEquals("pages/search/search?mailNo=$tn", jump.data!!.getQueryParameter("page"))
        assertFalse(jump.dataString!!.contains("local-user"))
        assertNull(jump.extras)
        assertNull(Apps.ofPackage(Apps.PKG_TAOBAO))
    }

    @Test fun taobaoSearchIsReadOnlyAndSkipsInactiveInvalidAndAlreadyCodedOrders() {
        assertNotNull(TaobaoParcels.search(order.copy(status = "已送达"), now))
        for (row in listOf(display, order.copy(pickupCode = "01-1122"), order.copy(status = "运输中"),
            order.copy(status = "已取件"), order.copy(trackingNo = "TEST12345678901&extra=5"),
            order.copy(updatedAt = now - ParcelTime.MAX_AGE_MS - 1),
            order.copy(raw = """{"traces":[{"status":"OUT_CABINET"}]}"""))) {
            assertNull(TaobaoParcels.search(row, now))
        }
    }

    @Test fun combinedCardQueriesOneLocalPddOrderButNeverAnotherRecipient() {
        assertEquals(order, TaobaoParcels.target(display, listOf(order, display), now))
        assertEquals(display, TaobaoParcels.target(display, listOf(order, order.copy(key = "other")), now))
        assertEquals(display, TaobaoParcels.target(display, listOf(order.copy(phoneTail = "4321")), now))
        val completed = display.copy(status = "已取件")
        assertEquals(completed, TaobaoParcels.target(completed, listOf(order), now))
    }

    private fun card(t: String, code: String) = JSONObject().put("mailNo", t)
        .put("logisticsStatus", "AGENT_SIGN")
        .put("packageStation", JSONObject().put("authCode", code).toString())

    @Test fun freshListAfterSearchOnlyFillsOneUnambiguousCurrentWaybill() {
        val list = JSONArray().put(card(tn, "03-1122")).put(card("OTHER12345678901", "03-1123"))
        val cards = ParcelParser.parseCards(list, display.accountUid, "", now)
        val found = ParcelParser.combineLookup(listOf(display) + cards, tn)!!
        assertEquals("03-1122", StationMatch.merge(order, found, now)?.pickupCode)
        list.put(card(tn, "03-1125"))
        val conflict = ParcelParser.parseCards(list, display.accountUid, "", now)
        assertNull(ParcelParser.combineLookup(conflict, tn))
        assertNull(ParcelParser.combineLookup(cards + display.copy(accountUid = "other"), tn))
    }

    @Test fun returningFromTaobaoOnlyChecksTheOrderThatWasOpened() {
        val app = RuntimeEnvironment.getApplication()
        val db = PickupDb.get(app)
        db.upsertParcels(listOf(order))
        assertTrue(AutoFetch.lookupStationCode(app, order.key, "OTHER12345678901").contains("运单已变化"))
        assertTrue(AutoFetch.lookupStationCode(app, order.key, tn).contains("登录"))
        assertTrue(db.confirmNotice(order.key, tn, "01-0658"))
        assertEquals("取件码已更新", AutoFetch.lookupStationCode(app, order.key, tn))
        db.dismissParcel(order.key)
        assertEquals("包裹已移除", AutoFetch.lookupStationCode(app, order.key, tn))
    }
}
