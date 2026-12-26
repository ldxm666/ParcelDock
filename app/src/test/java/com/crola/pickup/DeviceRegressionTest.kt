package com.crola.pickup

import com.crola.pickup.model.Apps
import com.crola.pickup.model.Goods
import com.crola.pickup.model.Parcel
import com.crola.pickup.model.Purchase
import com.crola.pickup.store.CainiaoView
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.PickupController
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DeviceRegressionTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: PickupDb
    private val now = System.currentTimeMillis()
    private val view = CainiaoView("1000000000001", "1000000000002")
    private val common = JSONObject().put("orderCode", "ORDER00000000001").put("receiverTel", "100****0001")
    private val web = Parcel("web", Apps.CAINIAO, view.web, "内置", "01-2200",
        trackingNo = "TEST00000001111", stationName = "示例驿站", updatedAt = now, status = "已签收",
        raw = common.toString().dropLast(1) + ""","pkgSource":"XIANYU","isTao":1,"broken":"cut""")
    private val hook = web.copy(key = "hook", accountUid = view.hook, accountLabel = "Hook", status = "SIGN",
        raw = JSONObject().put("packageImageUrl", "https://img.alicdn.com/photo.jpg")
            .put("packageJumpParams", JSONObject().put("input", JSONObject().put("logisticPreData",
                JSONObject(common.toString()).put("itemTitle", "示例杯子").put("goodsNum", 2))).toString())
            .put("pkgSource", "XIANYU").toString().dropLast(1) + ""","last":{"banner":"cu""")

    @Before fun start() {
        context.deleteDatabase(PickupDb.NAME)
        db = PickupDb(context)
        for (p in listOf(hook, web)) db.upsertAccount(p.app, p.accountUid, p.accountLabel, "", now)
        db.upsertCredential(Apps.CAINIAO, view.web, "example", "web", now)
    }
    @After fun finish() = db.close()

    @Test fun legacyCardRestoresTitlePhotoAndSpecificMarketplace() {
        val p = Purchase.fromRaw(hook.raw.replace("/", "\\/"))
        assertEquals("闲鱼", Purchase.fromRaw(web.raw).platform)
        assertEquals("闲鱼", Purchase.decode(p.encode()).platform)
        assertEquals(Goods("示例杯子", "", 2, "https://img.alicdn.com/photo.jpg"), p.items.single())
        assertEquals(p, Purchase.fromRaw(hook.raw))
        assertTrue(Purchase.fromRaw("""{"banner":{"image_url":"//img.alicdn.com/ad"},"truncated":"c""").isEmpty)
        assertTrue(Purchase.fromRaw("""{"packageImageUrl":"https://img.alicdn.com/unfinished""").cover.isBlank())
    }

    @Test fun duplicateSourcesShowOnceWithoutTransferringCredentialsOrKeys() {
        db.upsertParcels(listOf(hook, web))
        assertEquals(listOf(view), db.cainiaoViews())
        val controller = PickupController { db }
        val more = hook.copy(key = "other", trackingNo = "TEST00000001112", pickupCode = "01-2201")
        db.upsertParcels(listOf(more))
        val (accounts, cards) = controller.presentAccounts(db.accounts(), db.parcels(), db.cainiaoViews())
        assertEquals(2, accounts.single().parcelCount)
        assertEquals(2, cards.size)
        assertTrue(cards.all { it.accountUid == view.web })
        assertEquals(2, db.accounts().size)
        assertEquals(3, db.parcels().size)
        assertEquals(view.web, db.credentials(Apps.CAINIAO).single().uid)
        val merged = cards.single { it.parcel.trackingNo == web.trackingNo }
        assertEquals("示例杯子", merged.parcel.purchase.items.single().name)
        assertTrue(db.saveAppearance(merged.key, "带回", byteArrayOf(1,2,3)))
        val saved = db.parcels().filter { it.trackingNo == web.trackingNo }
        assertTrue(saved.all { it.note == "带回" && it.coverId.isNotEmpty() })
        assertEquals(1, saved.map { it.coverId }.distinct().size)
        assertTrue(db.saveAppearance(hook.key, "", resetCover = true))
        assertTrue(db.parcels().all { it.note.isBlank() && it.coverId.isEmpty() })
    }

    @Test fun splitSurvivesRefreshAndChoiceOutlivesParcelsButNotAccountRemoval() {
        db.upsertParcels(listOf(web, hook))
        db.setJoined(view, false)
        db.upsertParcels(listOf(hook, web))
        db.close()
        db = PickupDb(context)
        assertFalse(db.cainiaoViews().single().joined)
        val controller = PickupController { db }
        val (accounts, cards) = controller.presentAccounts(db.accounts(), db.parcels(), db.cainiaoViews())
        assertEquals(2, accounts.size)
        assertEquals(2, cards.size)
        db.setJoined(view, true)
        db.clearPickedParcels()
        assertTrue(db.parcels().isEmpty())
        assertEquals(listOf(view), db.cainiaoViews())
        db.deleteAccount(Apps.CAINIAO, view.hook)
        assertTrue(db.cainiaoViews().isEmpty())
        assertEquals(view.web, db.credentials(Apps.CAINIAO).single().uid)
    }

    @Test fun excludeDifferentRecipientsOrdersAndAmbiguousMatches() {
        db.upsertParcels(listOf(web, hook.copy(raw = hook.raw.replace("0001\"", "0002\"").replace("100****0001","100****0002"))))
        assertTrue(db.cainiaoViews().isEmpty())
        val other = "1000000000003"
        db.upsertAccount(Apps.CAINIAO, other, "", "", now)
        val t2 = "TEST00000001122"
        val t3 = "TEST00000001133"
        db.upsertParcels(listOf(web.copy(key = "a", trackingNo = t2),
            hook.copy(key = "b", trackingNo = t2, raw = hook.raw.replace("ORDER00000000001", "ORDER00000000002"))))
        assertTrue(db.cainiaoViews().isEmpty())
        db.upsertParcels(listOf(web.copy(key = "c", trackingNo = t3), hook.copy(key = "d", trackingNo = t3),
            hook.copy(key = "e", trackingNo = t3, accountUid = other)))
        assertTrue(db.cainiaoViews().isEmpty())
    }

    private fun traces(outAt: Long, inAt: Long, reverse: Boolean = false): String {
        val taken = JSONObject().put("status", "OUT_CABINET").put("statusTag", "已取件")
            .put("time", outAt).put("info", "您在代收点的快递已领取")
        val arrived = JSONObject().put("status", "IN_CABINET").put("statusTag", "待取件")
            .put("time", inAt).put("info", "代收点已入柜，请凭码取件")
        val list = if (reverse) listOf(arrived, taken) else listOf(taken, arrived)
        return JSONObject().put("tracking_number", web.trackingNo).put("shipping_name", "示例物流")
            .put("traces", org.json.JSONArray(list)).put("updateTime", now).toString()
    }

    @Test fun collectedCabinetWithStationProseWinsRegardlessOfOrdering() {
        for (reverse in listOf(false, true)) {
            val raw = traces(now - 2000, now - 5000, reverse)
            val parsed = com.crola.pickup.core.JsonScan.scan(Apps.PDD, raw).parcels.single { it.trackingNo == web.trackingNo }
            assertEquals("已取件", parsed.status)
            val incoming = web.copy(app = Apps.PDD, raw = raw, status = "待取件")
            db.upsertParcels(listOf(incoming))
            assertEquals("已取件", db.parcels().single().status)
            assertEquals(now - 2000, db.parcels().single().updatedAt)
        }
    }

    @Test fun arrivingAfterAnOldEventKeepsLatestState() {
        val raw = traces(now - 4000, now - 1000)
        val row = web.copy(app = Apps.PDD, raw = raw, status = "待取件", pickupCode = "")
        db.upsertParcels(listOf(row))
        assertEquals("待取件", db.parcels().single().status)
        assertTrue(com.crola.pickup.core.StationMatch.canQuery(row, now))
    }

    @Test fun legacyV13ExpiredPickupCannotReturnAfterReimport() {
        val old = now - 10L * 86400000L
        val raw = traces(old, old - 1000).dropLast(1) + ""","broken":"cut"""
        val row = web.copy(app = Apps.PDD, raw = raw, status = "待取件")
        db.writableDatabase.apply {
            execSQL("""INSERT INTO parcels(pkey,app,account_uid,pickup_code,tracking_no,status,updated_at,raw)
                VALUES('web','pdd','user','01-2200',?,'待取件',?,?)""", arrayOf(web.trackingNo, now, raw))
            version = 13
        }
        db.close()
        db = PickupDb(context)
        assertTrue(db.parcels().isEmpty())
        assertTrue(db.isDismissed("web", Apps.PDD, row.trackingNo))
        db.upsertParcels(listOf(row.copy(key = "echo", raw = "")))
        assertTrue(db.parcels().isEmpty())
        assertNull(com.crola.pickup.store.IngestHandler.sanitizeIncomingHookParcel(row, "user", "", true, now))
    }

    @Test fun lookupMessageDistinguishesNoMatchFromMissingCode() {
        val feedback = com.crola.pickup.service.AutoFetch.LookupFeedback()
        assertTrue(feedback.message().contains("网络"))
        fun record(code: String) = feedback.record(com.crola.pickup.standalone.cainiao.MtopResult(
            "test", "1", 200, emptyList(), code, "", null, false, null))
        record("FAIL_SYS_SESSION_EXPIRED")
        assertTrue(feedback.message().contains("登录"))
        record("SUCCESS")
        assertTrue(feedback.message().contains("核对"))
        feedback.matched = true
        assertTrue(feedback.message().contains("已匹配"))
    }

    @Test fun standaloneWaitingSearchDoesNotNeedAnInstalledClient() {
        val waiting = web.copy(key = "pdd:sim", app = Apps.PDD, accountUid = "order",
            status = "待取件", pickupCode = "", raw = "", phoneTail = "")
        db.upsertParcels(listOf(waiting))
        val tracking = waiting.trackingNo
        assertTrue(com.crola.pickup.core.StationMatch.needsCode(waiting, now))
        val info = JSONObject().put("mailNo", tracking).put("logisticsStatus", "AGENT_SIGN")
        val station = JSONObject().put("stationName", "示例站").put("authCode", "20-6789")
        val inner = JSONObject().put("packageInfo", info.toString()).put("packageStation", station.toString())
        val body = JSONObject().put("data", JSONObject().put("data", inner))
        val found = com.crola.pickup.standalone.cainiao.ParcelParser.parseMiniappSearch(body, tracking, "u", "", now)!!
        assertTrue(db.applyStationResult(waiting.key, found))
        val result = db.parcels().single()
        assertEquals("20-6789", result.pickupCode)
        assertEquals("示例站", result.stationName)
        assertFalse(com.crola.pickup.core.StationMatch.needsCode(result, now))
        assertFalse(db.applyStationResult(waiting.key, found))
    }

    @Test fun stationInSerializedDetailOnlySuppliesCodeForMatchingWaybill() {
        val service = JSONObject().put("deliveryCode", "21-0018").put("mailNo", web.trackingNo)
        val ext = JSONObject().put("SERVICE_PROVIDER_SERVICE", service.toString())
        val detail = JSONObject().put("mailNo", web.trackingNo).put("extPackageAttr", ext.toString())
            .put("status", JSONObject().put("statusCode", "AGENT_SIGN"))
        val root = JSONObject().put("result", detail)
        fun parse() = com.crola.pickup.standalone.cainiao.ParcelParser.parseDetailMailNo(root, web.trackingNo, "u", "", now)
        assertEquals("21-0018", parse()?.pickupCode)
        service.put("mailNo", "OTHER00000022")
        detail.put("extPackageAttr", JSONObject().put("SERVICE_PROVIDER_SERVICE", service.toString()))
        assertNull(parse())
    }

    @Test fun alreadyCollectedAndStaleCodesCannotBeTakenFromHistory() {
        val arrived = JSONObject().put("time", now - 16000).put("actionCode", "AGENT_SIGN").put("desc", "取件码 09-0089")
        val updated = JSONObject().put("time", now).put("actionCode", "AGENT_SIGN").put("desc", "已重新入库")
        val detail = JSONObject().put("mailNo", web.trackingNo)
            .put("detailList", org.json.JSONArray(listOf(arrived, updated)))
        val root = JSONObject().put("result", org.json.JSONArray().put(detail))
        val p = com.crola.pickup.standalone.cainiao.ParcelParser.parseDetailMailNo(root, web.trackingNo, "u", "", now)
        assertEquals("", p?.pickupCode)
        val row = web.copy(app = Apps.PDD, pickupCode = "", status = "已取件")
        assertFalse(com.crola.pickup.core.StationMatch.needsCode(row, now))
        assertFalse(com.crola.pickup.core.StationMatch.needsCode(row.copy(status = "运输中"), now))
    }

    @Test fun noticeRequiresOneCodeAndCorrectWaybillAndDoesNotReplaceOtherSources() {
        val fields = com.crola.pickup.core.ParcelFields
        val tn = web.trackingNo
        assertEquals("02-503", fields.noticeCode("取件码【02-503】，请到示例站取件", tn))
        assertEquals("02-503", fields.noticeCode("02-503", tn))
        for (bad in listOf("取件码 02-503，取件码 02-504", "运单号 OTHER000001，取件码 02-503",
            "登录验证码为123455", "出库码 006688", "包裹尾号1234，取件码 02-503")) {
            assertEquals("", fields.noticeCode(bad, tn))
        }
        val row = web.copy(app = Apps.PDD, pickupCode = "", status = "待取件", raw = "")
        db.upsertParcels(listOf(row))
        assertFalse(db.confirmNotice(row.key, "OTHER000001", "02-503"))
        assertTrue(db.confirmNotice(row.key, tn, "02-503"))
        assertFalse(db.confirmNotice(row.key, tn, "02-504"))
        assertEquals("02-503", db.parcels().single().pickupCode)
        assertEquals("", db.parcels().single().raw)
    }

    @Test fun searchCardCanEnrichOnlyItsOwnWaybillAndMustNotSendConflictingCodes() {
        val parser = com.crola.pickup.standalone.cainiao.ParcelParser
        val info = JSONObject().put("mailNo", web.trackingNo).put("packageId", "TEST1234")
        val root = JSONObject().put("packageInfo", info)
        assertEquals("TEST1234", parser.matchedPackageId(root, web.trackingNo))
        assertEquals("", parser.matchedPackageId(root, "OTHER000001"))
        val found = web.copy(pickupCode = "", status = "待取件", raw = "")
        val card = found.copy(pickupCode = "03-1288")
        val wrong = card.copy(trackingNo = "OTHER000001", pickupCode = "03-1289")
        assertEquals("03-1288", parser.combineLookup(listOf(found, card, wrong), web.trackingNo)?.pickupCode)
        assertNull(parser.combineLookup(listOf(card, card.copy(pickupCode = "03-1234")), web.trackingNo))
        assertNull(parser.combineLookup(listOf(card, card.copy(accountUid = "other")), web.trackingNo))
    }

    @Test fun migrationFromV12BackfillsOnlyMissingPurchaseData() {
        db.upsertParcels(listOf(web, hook))
        db.saveAppearance(web.key, "留存")
        db.writableDatabase.apply {
            execSQL("DROP TRIGGER forget_view")
            execSQL("DROP TABLE cainiao_views")
            execSQL("UPDATE parcels SET purchase=''")
            version = 12
        }
        db.close()
        db = PickupDb(context)
        assertEquals(listOf(view), db.cainiaoViews())
        assertTrue(db.parcels().all { it.note == "留存" })
        assertEquals("示例杯子", db.parcels(view.hook).single().purchase.items.single().name)
    }
}
