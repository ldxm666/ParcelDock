package com.crola.pickup

import com.crola.pickup.core.JsonScan
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.standalone.douyin.DouyinParcelParser
import com.crola.pickup.standalone.h5.H5ResponseBridge
import com.crola.pickup.standalone.jd.JdParcelParser
import com.crola.pickup.standalone.pdd.PddStandalone
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.ParcelTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for v1.0.2:
 *  - PDD Hook JSON scanning (trackbox combine_list, shipping/track traces + cabinet_info, station package_list)
 *  - PDD Hook sanitization when user relies on Hook without manual login (even after credential auto-capture)
 *  - JD Express & JD Mall H5 JSON parsing
 *  - Douyin Mall H5 order & logistics JSON parsing
 *
 * Uses strictly synthetic demo fixtures (zero real account/tracking/phone data).
 */
class V102ParsersAndHookTest {

    private val now = ParcelTime.parseDateTime("2026-12-23 12:00:00")

    @Test
    fun pddTrackboxCombineListPropagatesStationAndStripsPrefix() {
        val json = """
            {
              "success": true,
              "result": {
                "combine_list": [
                  {
                    "company_name": "阳光花园多多驿站",
                    "address": "示例路 88 号驿站",
                    "combine_track_list": [
                      {
                        "order_sn": "261223-10000001",
                        "tracking_number": "YT0000000000001",
                        "shipping_name": "圆通快递",
                        "pick_code": "取件码 12-3-4567",
                        "status_desc": "待取件"
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()
        val f = JsonScan.scan(Apps.PDD, json)
        assertEquals(1, f.parcels.size)
        val p = f.parcels.first()
        assertEquals("12-3-4567", p.pickupCode)
        assertEquals("YT0000000000001", p.trackingNo)
        assertEquals("阳光花园多多驿站", p.stationName)
        assertEquals("圆通快递", p.carrier)
    }

    @Test
    fun pddShippingTrackFoldsTracesAndCabinetInfoIntoSingleParcel() {
        val json = """
            {
              "shipping": {
                "tracking_number": "ZT0000000000002",
                "shipping_name": "中通快递",
                "shipping_status": 20,
                "cabinet_info": {
                  "cabinet_name": "星河驿站",
                  "pick_code": "8-1-2048",
                  "address": "星河小区北门驿站",
                  "shelf": "A2"
                },
                "scan_code_info": {
                  "scan_code_display": "DDDEMO202612230001"
                },
                "traces": [
                  {
                    "statusTag": "待取件",
                    "info": "快件已到达星河驿站，凭取件码领取",
                    "time": "2026-12-23 10:15:00"
                  }
                ]
              }
            }
        """.trimIndent()
        val f = JsonScan.scan(Apps.PDD, json)
        assertEquals(1, f.parcels.size)
        val p = f.parcels.first()
        assertEquals("ZT0000000000002", p.trackingNo)
        assertEquals("8-1-2048", p.pickupCode)
        assertEquals("星河驿站", p.stationName)
        assertEquals("待取件", p.status)
        assertEquals("DDDEMO202612230001", p.barcode)
    }

    @Test
    fun pddHookSanitizerAllowsInTransitAndTrackinglessPickupEvenWhenCredExists() {
        val transit = Parcel(
            key = "k1",
            app = Apps.PDD,
            accountUid = "10000001",
            accountLabel = "",
            pickupCode = "",
            trackingNo = "YD0000000000003",
            carrier = "韵达快递",
            status = "运输中",
            updatedAt = now - 3600_000L,
            raw = """{"tracking_number":"YD0000000000003","traces":[{"statusTag":"运输中","time":"2026-12-23 10:00:00"}]}""",
        )
        val cleanTransit = IngestHandler.sanitizeIncomingHookParcel(transit, "10000001", "演示账号", hasSavedCred = true, now = now)
        assertNotNull("In-transit PDD hook parcel must not be dropped when cred exists", cleanTransit)

        val cabinetOnly = Parcel(
            key = "k2",
            app = Apps.PDD,
            accountUid = "10000001",
            accountLabel = "",
            pickupCode = "5-2-3011",
            trackingNo = "",
            stationName = "示例多多驿站",
            status = "待取件",
            updatedAt = now,
            raw = """{"code":"5-2-3011","pickupCodeTip":"凭码取件","companyName":"示例多多驿站"}""",
        )
        val cleanCab = IngestHandler.sanitizeIncomingHookParcel(cabinetOnly, "10000001", "演示账号", hasSavedCred = true, now = now)
        assertNotNull("Tracking-less waiting CabinetInfo pickup code must not be dropped", cleanCab)

        val bareOrderRow = Parcel(
            key = "k3",
            app = Apps.PDD,
            accountUid = "10000001",
            accountLabel = "",
            pickupCode = "",
            trackingNo = "YD0000000000004",
            status = "4",
            updatedAt = now,
            raw = """{"order_goods":[],"order_amount":1990,"combined_order_status":4,"tracking_number":"YD0000000000004"}""",
        )
        assertNull("Bare historical PDD order row must still be dropped", IngestHandler.sanitizeIncomingHookParcel(bareOrderRow, "10000001", "演示账号", hasSavedCred = true, now = now))
    }

    @Test
    fun jdParcelParserExtractsWaybillPickupCodeAndFiltersCancelledAndOld() {
        val json = """
            {
              "code": "0",
              "orderList": [
                {
                  "orderId": "900000000001",
                  "waybillCode": "JDVA00000000001",
                  "stationName": "示例京东快递服务站",
                  "pickupCode": "取件码 3-2-1088",
                  "waybillStatusName": "待取件",
                  "opeTime": "2026-12-23 09:30:00"
                },
                {
                  "orderId": "900000000002",
                  "waybillCode": "JDVA00000000002",
                  "wlInfo": {
                    "opeTitle": "派送中",
                    "opeRemark": "快递员正在派件",
                    "opeTime": "2026-12-23 11:00:00"
                  }
                },
                {
                  "orderId": "900000000003",
                  "waybillCode": "JDVA00000000003",
                  "orderStatusName": "已取消",
                  "opeTime": "2026-12-23 08:00:00"
                },
                {
                  "orderId": "900000000004",
                  "waybillCode": "JDVA00000000004",
                  "waybillStatusName": "已签收",
                  "opeTime": "2026-12-10 08:00:00"
                }
              ]
            }
        """.trimIndent()
        val parcels = JdParcelParser.parseJson(json, "jd_demo", "jd_demo", now)
        assertEquals(2, parcels.size)
        val ready = parcels.first { it.trackingNo == "JDVA00000000001" }
        assertEquals(Apps.JD, ready.app)
        assertEquals("3-2-1088", ready.pickupCode)
        assertEquals("示例京东快递服务站", ready.stationName)
        assertEquals("京东快递", ready.carrier)
        val transit = parcels.first { it.trackingNo == "JDVA00000000002" }
        assertEquals("派送中", transit.status)
        assertEquals("京东快递", transit.carrier)
    }

    @Test
    fun douyinParcelParserExtractsLogisticsAndTracePickupCode() {
        val listJson = """
            {
              "code": "0",
              "data": {
                "orders": [
                  {
                    "order_id": "690000000000000101",
                    "order_status_desc": "已发货",
                    "logistics_info": {
                      "tracking_no": "SF0000000000001",
                      "company_name": "顺丰速运",
                      "station_name": "青松小区丰巢柜",
                      "track_list": [
                        {
                          "context": "快件已存入丰巢柜，取件码：765432，请及时领取",
                          "time": "2026-12-23 10:40:00"
                        }
                      ]
                    }
                  },
                  {
                    "order_id": "690000000000000102",
                    "order_status_desc": "待付款"
                  }
                ]
              }
            }
        """.trimIndent()
        val orderIds = DouyinParcelParser.extractOrderIds(listJson)
        assertEquals(listOf("690000000000000101"), orderIds)

        val parcels = DouyinParcelParser.parseJson(listJson, "dy_demo", "抖音演示", now)
        assertEquals(1, parcels.size)
        val p = parcels.first()
        assertEquals(Apps.DOUYIN, p.app)
        assertEquals("SF0000000000001", p.trackingNo)
        assertEquals("765432", p.pickupCode)
        assertEquals("青松小区丰巢柜", p.stationName)
        assertEquals("顺丰速运", p.carrier)
        assertTrue(p.status.contains("待取") || p.status.contains("已发货"))
    }

    @Test
    fun pddH5LoginJsonResponseCapturesTokenAndUidDirectly() {
        val json = """{"uid":"20000008","uin":"DEMO_UIN_01","access_token":"DEMO_ACCESS_TOKEN_1234567890"}"""
        val s = PddStandalone.parseH5SessionFromJson(json)
        assertNotNull(s)
        assertEquals("20000008", s!!.uid)
        assertEquals("DEMO_ACCESS_TOKEN_1234567890", s.accessToken)
    }

    @Test
    fun h5DomParserExtractsJdAndDouyinParcelsAndPickupCodes() {
        val jdDom = """
            我的快递
            京东快递 JDVA00000000088
            示例花园京东快递柜
            待取件 取件码：6-4-1208
        """.trimIndent()
        val jdParcels = H5ResponseBridge.parseDomToParcels(Apps.JD, "jd_demo", "jd_demo", jdDom, now)
        assertEquals(1, jdParcels.size)
        assertEquals(Apps.JD, jdParcels.first().app)
        assertEquals("6-4-1208", jdParcels.first().pickupCode)
        assertEquals("JDVA00000000088", jdParcels.first().trackingNo)

        val dyDom = """
            抖音商城订单物流
            圆通速递 YT0000000000099
            星光小区菜鸟驿站
            已到站 取件码 11-2-3045
        """.trimIndent()
        val dyParcels = H5ResponseBridge.parseDomToParcels(Apps.DOUYIN, "dy_demo", "抖音演示", dyDom, now)
        assertEquals(1, dyParcels.size)
        assertEquals(Apps.DOUYIN, dyParcels.first().app)
        assertEquals("11-2-3045", dyParcels.first().pickupCode)
        assertEquals("YT0000000000099", dyParcels.first().trackingNo)
    }

    @Test
    fun douyinYataNestedJsonStringExtractsOrderIdAndParcel() {
        val yataJson = """
            {
              "status_code": 0,
              "yata_data": {
                "data": {
                  "order_card_1": {
                    "fields": "{\"order_id\":\"690000000000000202\",\"order_status_desc\":\"已发货\",\"logistics_info\":{\"tracking_no\":\"ZT0000000000077\",\"company_name\":\"中通快递\",\"track_list\":[{\"context\":\"快件已到达演示驿站，取件码 9-3-2201\",\"time\":\"2026-12-23 11:20:00\"}]}}"
                  }
                }
              }
            }
        """.trimIndent()
        val ids = DouyinParcelParser.extractOrderIds(yataJson)
        assertEquals(listOf("690000000000000202"), ids)
        val parcels = DouyinParcelParser.parseJson(yataJson, "dy_demo", "抖音演示", now)
        assertEquals(1, parcels.size)
        assertEquals("ZT0000000000077", parcels.first().trackingNo)
        assertEquals("9-3-2201", parcels.first().pickupCode)
        assertEquals("中通快递", parcels.first().carrier)
    }

    @Test
    fun jdLopSearchOrderExtractsReceiveCodeAndRoute() {
        val lopJson = """
            {
              "receiveData": {
                "total": 1,
                "orderInfos": [
                  {
                    "waybillCode": "JDV000000000555",
                    "waybillStatusName": "待取件",
                    "cusBaseInfo": {
                      "receiveCode": "8-5-4321",
                      "stationName": "云帆花园京东服务站"
                    },
                    "routeList": [
                      {
                        "opeTitle": "已到达驿站",
                        "opeRemark": "您的快件已存入云帆花园京东服务站，取件码 8-5-4321",
                        "opeTime": "2026-12-23 11:30:00"
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()
        val parcels = JdParcelParser.parseJson(lopJson, "jd_demo", "jd_demo", now)
        assertEquals(1, parcels.size)
        val p = parcels.first()
        assertEquals(Apps.JD, p.app)
        assertEquals("JDV000000000555", p.trackingNo)
        assertEquals("8-5-4321", p.pickupCode)
        assertEquals("云帆花园京东服务站", p.stationName)
        assertEquals("京东快递", p.carrier)
    }

    @Test
    fun douyinCookieHeaderSanitizesNonAsciiValues() {
        val header = com.crola.pickup.standalone.douyin.DouyinAuth.buildSafeCookieHeader(
            linkedMapOf(
                "sessionid" to "demo_sess_123",
                "city_hint" to "成都",
                "bad\nkey" to "drop_me",
                "sid_tt" to "demo_sid_456",
            )
        )
        assertTrue(header.all { it in '\u0020'..'\u007e' })
        assertTrue(header.contains("sessionid=demo_sess_123"))
        assertTrue(header.contains("sid_tt=demo_sid_456"))
        assertTrue(!header.contains("bad"))
    }
}
