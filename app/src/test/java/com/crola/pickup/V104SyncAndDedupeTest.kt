package com.crola.pickup

import com.crola.pickup.core.JsonScan
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.standalone.cainiao.ParcelParser
import com.crola.pickup.store.ParcelTime
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for v1.0.4 reliability fixes:
 *  - Cainiao stringified `feature`, `packageJumpParams`, DinamicX `title`/`richTitle`, `lastLogisticDetail`,
 *    `AGENT_SIGN` status, `miniapp.package.search`, and `logisticsdetail` parsing
 *  - Cainiao `logisticsGmtModified` / `signedDate` timestamp extraction & stale signed-parcel pruning
 *  - `ParcelFields.awaitingPickup` vs `collected` on station-deposit prose and multi-row `matchingParcel`
 *
 * Strictly synthetic demo fixtures (zero real user data or secrets).
 */
class V104SyncAndDedupeTest {

    private val now = ParcelTime.parseDateTime("2026-12-25 16:30:00")

    @Test
    fun cainiaoStringifiedFeatureJumpParamsAndDinamicXTitleExtractPickupCode() {
        // 1. Live Cainiao PDS schema: packageStation.authCode="needSms" while `feature` is a JSON STRING!
        val pdsPkg = JSONObject(
            """
            {
              "mailNo": "ZT0000000004001",
              "partnerName": "中通快递",
              "logisticsStatus": "AGENT_SIGN",
              "logisticsGmtModified": "2026-12-25 15:10:00",
              "feature": "{\"isNotSelfPackInner\":\"false\",\"stationOrderPickUpCode\":\"18-2-4091\"}",
              "packageStation": {
                "authCode": "needSms",
                "stationName": "青松花园菜鸟驿站",
                "stationDeliveryAddress": "示例路10号^^^北门"
              }
            }
            """.trimIndent(),
        )
        val parsedPds = ParcelParser.parsePackageList(JSONArray().put(pdsPkg), "demo_u", "演示", now).single()
        assertEquals("ZT0000000004001", parsedPds.trackingNo)
        assertEquals("18-2-4091", parsedPds.pickupCode)
        assertEquals("青松花园菜鸟驿站", parsedPds.stationName)
        assertEquals("待取件", parsedPds.status)

        val scannedPds = JsonScan.scan(Apps.CAINIAO, pdsPkg.toString()).parcels.single()
        assertEquals("18-2-4091", scannedPds.pickupCode)
        assertEquals("待取件", scannedPds.status)

        // 2. Cainiao DinamicX card: pickup code in `packageJumpParams` JSON string + `serviceCardTitle`
        val dxJumpCard = """
            {
              "mailNo": "YT0000000004002",
              "cpCode": "YTO",
              "logisticStatus": "AGENT_SIGN",
              "packageJumpParams": "{\"url\":\"guoguo://go/logistic\",\"authCode\":\"7-3-1208\",\"serviceCardTitle\":\"星河小区菜鸟驿站\"}"
            }
        """.trimIndent()
        val scannedJump = JsonScan.scan(Apps.CAINIAO, dxJumpCard).parcels.single()
        assertEquals("YT0000000004002", scannedJump.trackingNo)
        assertEquals("7-3-1208", scannedJump.pickupCode)
        assertEquals("星河小区菜鸟驿站", scannedJump.stationName)
        assertEquals("待取件", scannedJump.status)

        // 3. Cainiao PickUpPackageDTO / DinamicX card: pickup code in `title` (no pickupCode key),
        //    while date text in `richTitle` ("11-24 12:14签收") is NOT misidentified as a pickup code.
        val dxTitleCard = """
            {
              "mailNo": "ZT0000000004003",
              "title": {"text": "A3-2048"},
              "packageSlotR1": {"text": "青松花园菜鸟驿站"},
              "packageUtArgs": {"mailNo": "ZT0000000004003", "logisticsStatus": "AGENT_SIGN"}
            }
        """.trimIndent()
        val scannedTitle = JsonScan.scan(Apps.CAINIAO, dxTitleCard).parcels.single()
        assertEquals("ZT0000000004003", scannedTitle.trackingNo)
        assertEquals("A3-2048", scannedTitle.pickupCode)

        val dxSignedCard = """
            {
              "mailNo": "ZT0000000004004",
              "cpCode": "ZTO",
              "logisticStatus": "SIGN",
              "title": {"text": "已签收"},
              "richTitle": {"attributedNodes": [{"type": "text", "text": "11-24 12:14签收"}]}
            }
        """.trimIndent()
        val scannedSigned = JsonScan.scan(Apps.CAINIAO, dxSignedCard).parcels.single()
        assertEquals("", scannedSigned.pickupCode)
        assertEquals("SIGN", scannedSigned.status)
    }

    @Test
    fun cainiaoMiniappSearchDetailMailNoAndOldSignedPruningWorkAccurately() {
        // 1. miniapp.package.search with AGENT_SIGN + lastLogisticDetail (no trailing 's')
        val searchJson = JSONObject(
            """
            {
              "data": {
                "data": {
                  "mailNo": "ZT0000000005001",
                  "title": "待取件",
                  "packageInfo": {
                    "inPackageList": false,
                    "mailNo": "ZT0000000005001",
                    "partnerName": "中通快递",
                    "logisticsStatus": "AGENT_SIGN",
                    "logisticsStatusDesc": "待取件",
                    "logisticsGmtModified": "2026-12-25 16:09:36",
                    "lastLogisticDetail": "您的快件已由云帆花园菜鸟驿站代收。请凭 5-1-3309 及时取件"
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val fromSearch = ParcelParser.parseMiniappSearch(searchJson, "ZT0000000005001", "demo_u", "演示", now)
        assertNotNull(fromSearch)
        assertEquals("ZT0000000005001", fromSearch!!.trackingNo)
        assertEquals("云帆花园菜鸟驿站", fromSearch.stationName)
        assertEquals("5-1-3309", fromSearch.pickupCode)
        assertEquals("待取件", fromSearch.status)
        assertEquals("中通快递", fromSearch.carrier)

        // 2. logisticsdetail oldest->newest detailList + SERVICE_PROVIDER_SERVICE.deliveryCode
        val detailJson = JSONObject(
            """
            {
              "data": {
                "result": [
                  {
                    "mailNo": "ZT0000000005002",
                    "status": {"statusCode": "AGENT_SIGN", "statusDesc": "待取件"},
                    "extPackageAttr": {
                      "SERVICE_PROVIDER_SERVICE": {
                        "deliveryCode": "14-2-8820",
                        "stationName": "阳光小区菜鸟驿站"
                      }
                    },
                    "detailList": [
                      {"desc": "已揽收", "status": "ACCEPT", "statusDesc": "已揽件", "time": "2026-12-23 10:00:00", "tpName": "中通快递"},
                      {"desc": "您的快件已由阳光小区菜鸟驿站代收", "status": "AGENT_SIGN", "statusDesc": "待取件", "time": "2026-12-25 16:00:00", "tpName": "中通快递"}
                    ]
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        val fromDetail = ParcelParser.parseDetailMailNo(detailJson, "ZT0000000005002", "demo_u", "演示", now)
        assertNotNull(fromDetail)
        assertEquals("14-2-8820", fromDetail!!.pickupCode)
        assertEquals("阳光小区菜鸟驿站", fromDetail.stationName)
        assertEquals("中通快递", fromDetail.carrier)
        assertEquals("待取件", fromDetail.status)

        // 3. Old signed Cainiao package (40 days ago) with `logisticsGmtModified` & `signedDate` MUST be dropped
        val oldSigned = JSONObject(
            """
            {
              "mailNo": "ZT0000000005003",
              "partnerName": "中通快递",
              "logisticsStatus": "SIGN",
              "logisticsStatusDesc": "已签收",
              "logisticsGmtCreated": "2026-11-12 16:25:10",
              "logisticsGmtModified": "2026-11-16 12:56:27",
              "signedDate": "2026-11-16 12:56:27",
              "lastLogisticDetail": "您已在示例菜鸟驿站完成取件"
            }
            """.trimIndent(),
        )
        assertEquals(
            ParcelTime.parseDateTime("2026-11-16 12:56:27"),
            ParcelTime.eventTimeMs(oldSigned.toString(), fallbackTs = now),
        )
        // Quoted 13-digit epoch ms inside Cainiao DinamicX `packageUtArgs.logisticsGmtModified`
        val dxEpochRaw = """{"mailNo":"ZT0000000005004","packageUtArgs":{"logisticsGmtModified":"1795493693000"}}"""
        assertEquals(1_795_493_693_000L, ParcelTime.eventTimeMs(dxEpochRaw, fallbackTs = now))
        assertTrue(
            "40-day-old signed Cainiao parcel must be filtered out",
            ParcelParser.parsePackageList(JSONArray().put(oldSigned), "demo_u", "演示", now).isEmpty(),
        )
    }

    @Test
    fun awaitingPickupCollectedAndMultiRowMatchingHandleCrossAppDuplicatesSafely() {
        // Station deposit wording mentioning "签收" + "取件码" is awaiting pickup, NOT collected
        val stationDeposit = "已签收，已放入青松花园菜鸟驿站，请凭取件码12-3-4567领取"
        assertTrue(ParcelFields.awaitingPickup(stationDeposit))
        assertFalse(ParcelFields.collected(stationDeposit))
        assertTrue(ParcelFields.awaitingPickup("AGENT_SIGN"))
        assertFalse(ParcelFields.collected("AGENT_SIGN"))
        assertTrue(ParcelFields.collected("您已在青松花园菜鸟驿站完成取件"))
        assertFalse(ParcelFields.awaitingPickup("您已在青松花园菜鸟驿站完成取件"))

        // Cross-app duplicate rows for the SAME waybill: matchingParcel resolves to the picked canonical row
        val pddRow = Parcel("pdd:1", Apps.PDD, "u1", "", pickupCode = "12-3-4567", trackingNo = "YT0000000006001", status = "待取件", updatedAt = now - 1000)
        val cnRow = Parcel("cn:1", Apps.CAINIAO, "u2", "", pickupCode = "12-3-4567", trackingNo = "YT0000000006001", status = "已签收", updatedAt = now)
        val ocrIncoming = Parcel("screen:1", Apps.SCREEN, "screen:local", "", pickupCode = "12-3-4567", trackingNo = "", status = "待取件", updatedAt = now)
        val matched = ParcelFields.matchingParcel(listOf(pddRow, cnRow), ocrIncoming)
        assertNotNull("Cross-app rows with the same waybill must match instead of creating a 3rd duplicate", matched)
        assertEquals("cn:1", matched!!.key)

        // Split shipments with TWO DISTINCT waybills sharing a code must still return null
        val splitB = pddRow.copy(key = "pdd:2", trackingNo = "YT0000000006002")
        assertNull(ParcelFields.matchingParcel(listOf(pddRow, splitB), ocrIncoming))

        // Standalone Cainiao `feature` JSON parsed by FastJSON with `actionCode=STA_SIGN` and old `preOccurTime`
        // MUST be recognized as picked/signed and rejected by retention policy (never leaking as active waiting pickup).
        val oldFeatureJson = """
            {
              "actionCode": "STA_SIGN",
              "preOccurTime": "2026-11-16 10:34:40",
              "cpPredictTime": "2026-11-18 14:00:00",
              "resourceCode": "ZTO",
              "stationName": "青松花园菜鸟驿站",
              "stationOrderPickUpCode": "3-1-9001"
            }
        """.trimIndent()
        val scannedOldFeature = JsonScan.scan(Apps.CAINIAO, oldFeatureJson).parcels.single()
        assertEquals("已签收", scannedOldFeature.status)
        assertTrue(ParcelFields.collected(scannedOldFeature.status))
        assertTrue(
            "Old STA_SIGN standalone feature must be skipped by retention gate",
            ParcelTime.shouldSkipIncoming(scannedOldFeature, isPicked = true, isReady = false, now = now),
        )
    }
}
