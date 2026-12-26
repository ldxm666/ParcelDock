package com.crola.pickup

import com.crola.pickup.core.CainiaoFacts
import com.crola.pickup.core.JsonScan
import com.crola.pickup.core.StationMatch
import com.crola.pickup.model.*
import com.crola.pickup.standalone.cainiao.ParcelParser
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.ParcelTime
import com.crola.pickup.ui.PickupController
import com.crola.pickup.ui.toUi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class V105PurchaseTest {
    private val now = System.currentTimeMillis()
    private val tn = "EXAMPLE000011"
    private val order = Parcel("order", Apps.PDD, "member", "", "", trackingNo = tn, status = "已送达", updatedAt = now)
    private val goods = """{"goods_name":"云朵杯","spec":"蓝色","goods_number":2,"thumb_url":"//img.pddpic.com/demo.png"}"""

    @Test fun productSurvivesHookWireAndAppearsInSearch() {
        val raw = """{"tracking_number":"$tn","shipping_name":"示例快递","statusTag":"运输中",
            "express_hint":{"message":"运输中"},"order_goods":[$goods,{"goods_name":"杯垫","goods_number":1}]}"""
        val scanned = JsonScan.scan(Apps.PDD, raw).parcels.single()
        val p = Parcel.fromJson(scanned.toJson().put("note", "不可写").put("coverId", "不可写"))
        assertEquals(2, p.purchase.items.size)
        assertEquals(Goods("云朵杯", "蓝色", 2, "https://img.pddpic.com/demo.png"), p.purchase.items.first())
        assertTrue(p.note.isEmpty() && p.coverId.isEmpty())
        val ui = p.copy(note = "周末带回").toUi()
        for (term in listOf("周末", "云朵杯", "蓝色", "杯垫", "拼多多")) assertTrue(term, ui.matchesLowerNeedle(term))
    }

    @Test fun onlyCatalogImagesOnTrustedHostsAreAllowed() {
        for (url in listOf("file:///private/1", "https://alicdn.com.evil.example/a", "https://localhost/a",
                "https://foo@img.alicdn.com/a", "https://img.alicdn.com:8080/a", "content://media/abc")) {
            assertTrue(Purchase.safeImage(url).isEmpty())
        }
        val prompt = Purchase.from(JSONObject("""{"title":"待取件","avatar":"//img.alicdn.com/test.jpg","logo":"x"}"""))
        assertTrue(prompt.items.isEmpty())
    }

    @Test fun platformAndPicturesAreTakenFromGoodsContext() {
        val card = JSONObject("""{"mailNo":"$tn","logisticsStatus":"AGENT_SIGN","source":"TAOBAO"}""")
            .put("feature", JSONObject("""{"itemTitle":"示例衬衫","itemPicUrl":"//img.alicdn.com/demo.jpg"}""").toString())
        val p = ParcelParser.parsePackageList(JSONArray().put(card), "mock", "", now).single()
        assertEquals("淘宝", p.purchase.label(p.app))
        assertEquals("示例衬衫", p.purchase.items.single().name)
        assertEquals("https://img.alicdn.com/demo.jpg", p.purchase.cover)
        assertEquals("菜鸟", Purchase().label(Apps.CAINIAO))
        val jd = Purchase.from(JSONObject("""{"skuList":[{"skuName":"样例键盘","imageUrl":"//img.360buyimg.com/a"}]}"""))
        assertEquals("京东", jd.label(Apps.JD))
        assertEquals("https://img.360buyimg.com/a", jd.cover)
        val dy = Purchase.from(JSONObject("""{"product_info":{"name":"样例笔记本","image":{"url_list":["//a.byteimg.com/a"]}}}"""))
        assertEquals("https://a.byteimg.com/a", dy.cover)
    }

    @Test fun stationAndOrderKeepOriginalMarketAndTitleInEitherOrder() {
        val merchant = order.copy(purchase = Purchase.from(JSONObject(goods)), note = "自定义", coverId = "custom")
        val station = order.copy(key = "station", app = Apps.CAINIAO, pickupCode = "04-501", status = "待取件")
        val controller = PickupController { error("no db") }
        for (rows in listOf(listOf(merchant, station), listOf(station, merchant))) {
            val ui = controller.deduplicateAcrossApps(rows.map { it.toUi() }).single()
            assertEquals("拼多多", ui.parcel.purchase.label(ui.parcel.app))
            assertEquals("云朵杯", ui.parcel.purchase.items.single().name)
            assertEquals("自定义", ui.parcel.note)
            assertEquals("custom", ui.parcel.coverId)
            assertEquals("04-501", ui.pickupCode)
        }
    }

    @Test fun strictStationMatchNeverReopensCollectedOrMismatchedOrders() {
        val response = order.copy(app = Apps.CAINIAO, status = "待取件", pickupCode = "03-901")
        assertTrue(StationMatch.canQuery(order.copy(status = "已签收"), now))
        assertEquals("03-901", StationMatch.merge(order, response, now)?.pickupCode)
        assertNull(StationMatch.merge(order, response.copy(trackingNo = ""), now))
        assertNull(StationMatch.merge(order, response.copy(trackingNo = "EXAMPLE000012"), now))
        assertNull(StationMatch.merge(order.copy(status = "已取件"), response, now))
        assertNull(StationMatch.merge(order.copy(phoneTail = "0001"), response.copy(phoneTail = "0002"), now))
        assertNull(StationMatch.merge(order, response.copy(updatedAt = now - 40 * ParcelTime.DAY_MS), now))
        assertFalse(StationMatch.canQuery(order.copy(status = "已签收", raw = "本人签收"), now))
    }

    @Test fun noTransportFallbackForOldCardsAndCachedPickupCodes() {
        val old = now - 40 * ParcelTime.DAY_MS
        val raw = JSONObject().put("mailNo", tn).put("pickUpCode", "03-901")
            .put("packageUtArgs", JSONObject().put("lastOccurTime", (old / 1000).toString()))
            .put("predictTime", now + 30000).put("gmtModified", now)
        val p = order.copy(app = Apps.CAINIAO, pickupCode = "03-901", raw = raw.toString(), status = "待取件")
        assertNull(CainiaoFacts.accepted(p, now))
        assertNull(IngestHandler.sanitizeIncomingHookParcel(p, "u", "", true, now))
        assertFalse(ParcelTime.parseDateTime("2026-02-31 18:00:00") > 0)
    }

    @Test fun searchFindsExactWaybillAndNewestEventInEitherDirection() {
        val latest = JSONObject().put("actionCode", "STA_SIGN").put("time", now)
        val older = JSONObject().put("status", "AGENT_SIGN").put("time", now - 1000)
        for (trace in listOf(listOf(latest, older), listOf(older, latest))) {
            val first = JSONObject().put("mailNo", "OTHER000011")
            val actual = JSONObject().put("mailNo", tn).put("detailList", JSONArray(trace))
            val detail = JSONObject().put("result", JSONArray().put(first).put(actual))
            assertEquals("已签收", ParcelParser.parseDetailMailNo(detail, tn, "u", "", now)?.status)
        }
    }
    @Test fun historicalListsAndMonthDayCardsCannotBeReclassifiedOnRefresh() {
        val old = """{"mailNo":"$tn","logisticsStatus":"TRANSPORT","partnerName":"示例快递"}"""
        val history = """{"historyPackageList":[$old]}"""
        assertTrue(JsonScan.scan(Apps.CAINIAO,history).parcels.isEmpty())
        assertTrue(ParcelParser.parse(JSONObject(history), "u", "", now).isEmpty())
        val body = JSONObject(old).put("richTitle", JSONObject().put("text", "12-10 12:14签收"))
            .put("gmtModified", now)
        val january = ParcelTime.parseDateTime("2027-01-03 15:20:00")
        assertTrue(ParcelParser.parsePackageList(JSONArray().put(body), "u", "", january).isEmpty())
        assertTrue(ParcelParser.parsePackageList(JSONArray().put(JSONObject(old).put("isHistory", true)), "u", "", now).isEmpty())
    }

    @Test fun separateOrderAndShippingCardsKeepBothKindsOfInformation() {
        val root = JSONObject("""{"orders":[{"order_sn":"DEMO","order_goods":[$goods]},
            {"order_sn":"DEMO","tracking_number":"$tn","express_hint":{"message":"运输中"}}]}""")
        val entry = com.crola.pickup.standalone.pdd.PddStandalone.extractOrdersFromResponse(root).orders.single()
        assertEquals("云朵杯", entry.purchase.items.single().name)
        assertEquals(tn, entry.json.optString("tracking_number"))
    }
    @Test fun miniappCanUseExplicitEnvelopeButNeverConflictingOrMissingProof() {
        val info = JSONObject().put("packageInfoDTO", JSONObject().put("authCode", "05-1228"))
            .put("logisticsStatus", "AGENT_SIGN")
        val data = JSONObject().put("packageInfo", info)
        assertNull(ParcelParser.parseMiniappSearch(data, tn, "u", "", now))
        data.put("mailNo", tn)
        assertEquals("05-1228", ParcelParser.parseMiniappSearch(data, tn, "u", "", now)?.pickupCode)
        info.getJSONObject("packageInfoDTO").put("mailNo", "OTHER000002")
        assertEquals("", ParcelParser.parseMiniappSearch(data, tn, "u", "", now)?.pickupCode)
        info.put("mailNo", "OTHER000001")
        assertNull(ParcelParser.parseMiniappSearch(data, tn, "u", "", now))
    }
}
