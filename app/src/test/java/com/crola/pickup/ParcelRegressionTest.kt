package com.crola.pickup

import com.crola.pickup.core.JsonScan
import com.crola.pickup.core.ParcelFields as Fields
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.standalone.cainiao.ParcelParser
import com.crola.pickup.standalone.douyin.DouyinParcelParser
import com.crola.pickup.standalone.jd.JdParcelParser
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.ui.ParcelState
import com.crola.pickup.ui.PickupController
import com.crola.pickup.ui.state
import com.crola.pickup.ui.toUi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ParcelRegressionTest {
    private val tn = "SF000000000011"
    private val now = System.currentTimeMillis()
    private val order = Parcel("order", Apps.PDD, "a", "测试", "", carrier = "顺丰",
        trackingNo = tn, status = "派送中", updatedAt = now)
    private val station = order.copy(key = "station", pickupCode = "02-3-0056", carrier = "",
        stationName = "示例驿站", status = "待取件", shelf = "二号架")

    @Test fun normalizeAndKeepLeadingZeros() {
        assertEquals("02-3-0056", Fields.pickup("取件码：０２ – ３－００５６"))
        assertEquals("001256", Fields.pickup("自提码 001256"))
        assertEquals(tn, Fields.tracking("运单号：ｓｆ 000000000011"))
        assertEquals("020034", Fields.pickupValue(JSONArray("""["needSms", {"code":"020034"}]""")))
        assertEquals(tn, Fields.trackingFrom(JSONObject().put("mailNo", "****").put("waybillNo", tn)))
    }

    @Test fun noPhonesDatesFlagsOrStationIdentities() {
        for (raw in listOf("13800000000", "2026-12-23", "null", "needSms", "****", "CS80" + "0".repeat(16))) {
            assertEquals("", Fields.tracking(raw))
            assertEquals("", Fields.pickup(raw))
        }
        assertTrue(JsonScan.scan(Apps.PDD, """{"login":{"verify_code":"123456","phone":"13800000000"}}""").isEmpty)
        assertTrue(JsonScan.scan(Apps.CAINIAO, """{"result":{"verifyCode":"123456","captcha":true}}""").parcels.isEmpty())
    }

    @Test fun matchingOrderAndStationFillEachOthersGaps() {
        for (rows in listOf(listOf(order, station), listOf(station, order))) {
            val p = Fields.combine(rows).single()
            assertEquals(tn, p.trackingNo)
            assertEquals("02-3-0056", p.pickupCode)
            assertEquals("顺丰", p.carrier)
            assertEquals("二号架", p.shelf)
            assertEquals(ParcelState.READY, p.state())
        }
    }

    @Test fun preserveStatusBarcodeAndNewerCode() {
        val previous = station.copy(barcode = "parcel-scan", status = "已取件")
        val merged = Fields.combine(listOf(previous, order.copy(updatedAt = now + 1))).single()
        assertEquals("parcel-scan", merged.barcode)
        assertEquals(ParcelState.PICKED, merged.state())
        assertEquals(station.pickupCode, Fields.combine(listOf(station, station.copy(
            updatedAt = now - 1, pickupCode = "01-1-0001"))).single().pickupCode)
    }

    @Test fun distinctUsersAndPhysicalParcelsDoNotCollapse() {
        assertEquals(4, Fields.combine(listOf(station, station.copy(accountUid = "b"),
            station.copy(app = Apps.CAINIAO), station.copy(trackingNo = "SF000000000012"))).size)
        val other = station.copy(trackingNo = "SF000000000012")
        assertFalse(Fields.compatible(station, other))
        assertNull(Fields.matchingParcel(listOf(other, station), station.copy(trackingNo = "")))
        assertSame(station, Fields.matchingParcel(listOf(other, station), station.copy(stationName = "")))
        assertFalse(Fields.compatible(station, other.copy(trackingNo = "", stationName = "另一站")))
        assertTrue(Fields.compatible(station, station.copy(trackingNo = "")))
    }

    @Test fun cainiaoNestedStationAndFeatureAgreeAcrossSources() {
        val pkg = JSONObject("""{"waybillNo":"$tn","partnerName":"顺丰","packageStation":{
            "authCode":"needSms","stationName":"示例驿站","stationDeliveryAddress":"北门^^^服务台",
            "stationShelfMap":{"text":"二号架"}},
            "feature":{"stationOrderPickUpCode":"取件码：０２－３－００５６"}}""")
        val h5 = ParcelParser.parsePackageList(JSONArray().put(pkg), "a", "test", now).single()
        val hook = JsonScan.scan(Apps.CAINIAO, pkg.toString()).parcels.single()
        for (p in listOf(h5, hook)) {
            assertEquals(tn, p.trackingNo)
            assertEquals(station.pickupCode, p.pickupCode)
            assertEquals(station.stationName, p.stationName)
            assertEquals("二号架", p.shelf)
            assertEquals("北门服务台", p.stationAddress)
        }
    }

    @Test fun cainiaoPickupWithoutTrackingIsNotLost() {
        val data = JSONArray("""[{"packageStation":{"authCode":"06-1-0023","stationName":"北门驿站"}},
            {"packageStation":{"authCode":"needVerify"}},{"feature":{"stationOrderPickUpCode":"needAuth"}}]""")
        val p = ParcelParser.parsePackageList(data, "a", "test", now).single()
        assertEquals("06-1-0023", p.pickupCode)
        assertTrue(p.trackingNo.isEmpty())
    }

    @Test fun hookMultiPackageGroupRetainsTrackinglessRows() {
        val json = """{"combine_list":[{"company_name":"南门驿站","combine_track_list":[
            {"pick_code":"1-2-1111"},{"pick_code":"1-2-2222"}]}]}"""
        assertEquals(setOf("1-2-1111","1-2-2222"), JsonScan.scan(Apps.PDD, json).parcels.map { it.pickupCode }.toSet())
    }

    @Test fun duplicateHookObservationsKeepLatestStationAndStatus() {
        val json = """{"data":{"packages":[
            {"mailNo":"$tn","partnerName":"顺丰","logisticsStatus":"运输中"},
            {"mailNo":"$tn","packageStation":{"authCode":"02-3-0056","stationName":"示例驿站"},
             "stationShelfMap":"二号架","logisticsStatus":"WAIT_PICKUP"}
        ]}}"""
        val merged = JsonScan.scan(Apps.CAINIAO, json).parcels.single()
        assertEquals(tn, merged.trackingNo)
        assertEquals("02-3-0056", merged.pickupCode)
        assertEquals("示例驿站", merged.stationName)
        assertEquals("二号架", merged.shelf)
        assertTrue(Fields.awaitingPickup(merged.status))
    }

    @Test fun signedInHookStillAllowsRealTrackingOnlyUpdate() {
        val p = order.copy(app = Apps.CAINIAO)
        assertNotNull(IngestHandler.sanitizeIncomingHookParcel(p, "a", "test", true, now))
        assertNull(IngestHandler.sanitizeIncomingHookParcel(p.copy(trackingNo = "", pickupCode = "needSms"),
            "a", "test", true, now))
    }

    @Test fun pendingSignatureIsNotCollected() {
        assertEquals(ParcelState.TRANSIT, order.copy(status = "待签收").state())
        assertEquals(ParcelState.TRANSIT, order.copy(status = "未签收").state())
        assertEquals(ParcelState.READY, station.copy(status = "驿站已代收，请取件").state())
        assertEquals(ParcelState.PICKED, station.copy(status = "已签收").state())
    }

    @Test fun allAccountsViewFillsInTheWaybillAndKeepsAnActionableKey() {
        val controller = PickupController { error("No database needed") }
        val arrival = station.copy(app = Apps.CAINIAO, accountUid = "c")
        for (rows in listOf(listOf(order, arrival), listOf(arrival, order))) {
            val ui = controller.deduplicateAcrossApps(rows.map { it.toUi() }).single()
            assertEquals(arrival.key, ui.key)
            assertEquals("顺丰", ui.parcel.carrier)
            assertEquals(tn, ui.parcel.trackingNo)
            assertEquals(station.pickupCode, ui.pickupCode)
            assertEquals(ParcelState.READY, ui.state)
        }
    }

    @Test fun allAccountsViewKeepsSplitShipmentsAndAmbiguousCodeOnlyRows() {
        val controller = PickupController { error("No database needed") }
        val split = station.copy(key = "split", trackingNo = "SF000000000012")
        val codeOnly = station.copy(key = "code", trackingNo = "", app = Apps.SCREEN)
        val rows = listOf(codeOnly, station, split)
        for (order in listOf(rows, rows.reversed())) {
            assertEquals(3, controller.deduplicateAcrossApps(order.map { it.toUi() }).size)
        }
        val second = station.copy(key = "other", accountUid = "b")
        assertEquals(2, controller.deduplicateAcrossApps(listOf(station.toUi(), second.toUi())).size)
    }

    @Test fun nestedJdWaybillAndDouyinAliases() {
        val jd = JdParcelParser.parseJson("""{"receiveCode":"001256","wlInfo":{"waybillCode":"JDVA00000000001","stationName":"东门"}}""", "a", "test", now)
        assertTrue(jd.any { it.trackingNo == "JDVA00000000001" && it.pickupCode == "001256" })
        val dy = DouyinParcelParser.parseJson("""{"tracking_no":"***","waybill_no":"$tn","pick_code":"needSms","take_code":"１－２－３０１１","station_name":"东门"}""", "a", "test", now)
        assertTrue(dy.any { it.trackingNo == tn && it.pickupCode == "1-2-3011" })
    }
}
