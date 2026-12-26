package com.crola.pickup

import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.standalone.cainiao.ParcelParser
import com.crola.pickup.store.ParcelTime
import com.crola.pickup.store.PickupDb
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class V105RegressionTest {
    private lateinit var db: PickupDb
    private val now = System.currentTimeMillis()
    private val tn = "TEST000000101"
    private val order = Parcel("pdd:test", Apps.PDD, "member", "测试", "",
        trackingNo = tn, status = "已签收", updatedAt = now)
    private val station = Parcel("station", Apps.CAINIAO, "station_user", "", "08-2-0101",
        trackingNo = tn, status = "待取件", updatedAt = now, stationName = "示例驿站")

    @Before fun start() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(PickupDb.NAME)
        db = PickupDb(context)
    }

    @After fun finish() { db.close() }

    @Test fun bothLoginOrdersReconcileAndStayMerged() {
        for (reverse in listOf(false, true)) {
            db.clearAll()
            val early = order.copy(accountUid = "h5_demo", key = "web", status = "运输中")
            val real = order.copy(status = "待取件", pickupCode = station.pickupCode)
            val inputs = if (reverse) listOf(real, early) else listOf(early, real)
            for (p in inputs + inputs) {
                db.upsertAccount(p.app, p.accountUid, "", "", now)
                db.upsertParcels(listOf(p))
            }
            assertEquals("member", db.accounts().single().uid)
            assertEquals(1, db.accounts().single().parcelCount)
            assertEquals(station.pickupCode, db.parcels().single().pickupCode)
        }
    }

    @Test fun duplicateKeysAfterAccountMergePreserveFields() {
        db.upsertAccount(Apps.CAINIAO, "A", "", "", now)
        db.upsertAccount(Apps.CAINIAO, "B", "示例", "", now)
        db.upsertParcels(listOf(station.copy(accountUid = "A"), station.copy(key = "other",
            accountUid = "B", pickupCode = "", trackingNo = tn.lowercase(), shelf = "二号架")))
        db.mergeAccount(Apps.CAINIAO, "B", "A")
        assertEquals("二号架", db.parcels().single().shelf)
        assertEquals(station.pickupCode, db.parcels().single().pickupCode)
    }

    @Test fun historicalStatusWinsOverPredictionAndRefresh() {
        val old = now - 12 * ParcelTime.DAY_MS
        val raw = JSONObject().put("mailNo", tn).put("logisticsStatusDesc", "运输中")
            .put("feature", JSONObject().put("actionCode", "STA_SIGN").put("signedDate", old.toString()).toString())
            .put("gmtModified", now).put("predictTime", now + ParcelTime.DAY_MS)
        assertTrue(ParcelParser.parsePackageList(JSONArray().put(raw), "u", "", now).isEmpty())
        db.upsertParcels(listOf(station.copy(pickupCode = "", raw = raw.toString(), status = "运输中")))
        assertTrue(db.parcels().isEmpty())
    }

    @Test fun carrierOnlyAndUnknownCardsDoNotBecomeShipments() {
        val stub = JSONObject().put("mailNo", tn).put("partnerName", "示例物流").put("status", "999")
        assertTrue(ParcelParser.parsePackageList(JSONArray().put(stub), "u", "", now).isEmpty())
    }

    @Test fun rejectWrongWaybillEvenWhenItIsTheOnlyResult() {
        val other = JSONObject().put("mailNo", "TEST000000102").put("pickupCode", "71-0001")
        assertNull(ParcelParser.parseMiniappSearch(JSONObject().put("packageInfo", other), tn, "u", "", now))
        assertNull(ParcelParser.parseDetailMailNo(JSONObject().put("result", JSONArray().put(other)), tn, "u", "", now))
    }

    @Test fun cainiaoReadyCorrectsGenericPddSignatureButNeverManualPickup() {
        for (rows in listOf(listOf(order, station), listOf(station, order))) {
            db.clearAll()
            db.upsertParcels(rows)
            val purchase = db.parcels(order.accountUid).single()
            assertEquals(station.pickupCode, purchase.pickupCode)
            assertEquals("待取件", purchase.status)
            db.updateParcelStatus(order.key, "已取件")
            db.upsertParcels(listOf(station, order))
            assertTrue(db.parcels().all { it.status == "已取件" })
        }
    }
    @Test fun migrationFromV11MergesAliasesDropsHistoryAndPreservesData() {
        val context = RuntimeEnvironment.getApplication()
        context.openOrCreateDatabase(PickupDb.NAME, 0, null).use { legacy ->
            legacy.execSQL("""CREATE TABLE accounts(app TEXT,uid TEXT,label TEXT, phone TEXT,last_seen INTEGER,PRIMARY KEY(app,uid))""")
            legacy.execSQL("""CREATE TABLE credentials(app TEXT,uid TEXT,token TEXT,kind TEXT,updated_at INTEGER,PRIMARY KEY(app,uid))""")
            legacy.execSQL("CREATE TABLE config(k TEXT PRIMARY KEY,v TEXT DEFAULT '')")
            legacy.execSQL("CREATE TABLE dismissed_parcels(token TEXT PRIMARY KEY,dismissed_at INTEGER)")
            legacy.execSQL("""CREATE TABLE parcels(pkey TEXT PRIMARY KEY,app TEXT,account_uid TEXT,account_label TEXT DEFAULT '',
                pickup_code TEXT DEFAULT '', barcode TEXT DEFAULT '',code_type TEXT DEFAULT '',station TEXT DEFAULT '',
                address TEXT DEFAULT '',carrier TEXT DEFAULT '',tracking_no TEXT DEFAULT '',phone_tail TEXT DEFAULT '',
                shelf TEXT DEFAULT '',status TEXT DEFAULT '',updated_at INTEGER,raw TEXT DEFAULT '')""")
            for (uid in listOf("cn:demo", "demo")) {
                legacy.execSQL("INSERT INTO accounts VALUES('cainiao',?,'示例','',?)", arrayOf(uid, now))
                legacy.execSQL("INSERT INTO credentials VALUES('cainiao',?,'test','local',?)", arrayOf(uid, now))
            }
            legacy.execSQL("""INSERT INTO parcels(pkey,app,account_uid,pickup_code,tracking_no,status,updated_at,raw)
                VALUES('one','cainiao','cn:demo','03-1388',?,'待取件',?,'{"itemTitle":"示例花瓶","source":"TB"}')""",
                arrayOf(tn, now))
            legacy.execSQL("""INSERT INTO parcels(pkey,app,account_uid,shelf,tracking_no,status,updated_at)
                VALUES('two','cainiao','demo','三号架',?,'派送中',?)""", arrayOf(tn.lowercase(), now))
            legacy.execSQL("""INSERT INTO parcels(pkey,app,account_uid,tracking_no,status,updated_at,raw)
                VALUES('old','cainiao','demo','OLD0000015','运输中',?,?)""",
                arrayOf(now, JSONObject().put("actionCode","STA_SIGN").put("signedDate", now - 8 * ParcelTime.DAY_MS).toString()))
            legacy.version = 11
        }
        assertEquals("demo", db.accounts().single().uid)
        assertEquals("demo", db.credentials(Apps.CAINIAO).single().uid)
        val row = db.parcels().single()
        assertEquals("三号架", row.shelf)
        assertEquals("03-1388", row.pickupCode)
        assertEquals("示例花瓶", row.purchase.items.single().name)
        assertEquals("淘宝", row.purchase.platform)
        assertTrue(db.isDismissed("old", Apps.CAINIAO, "OLD0000015"))
    }

    @Test fun appearanceSurvivesSyncRestartAndCanBeReset() {
        val image = byteArrayOf(4, 5, 6)
        val tracked = order.copy(status = "派送中", raw = """{"order_goods":[{"goods_name":"小茶壶"}]}""")
        db.upsertParcels(listOf(tracked))
        assertTrue(db.saveAppearance(tracked.key, "  送人  ", image))
        db.upsertParcels(listOf(station, tracked.copy(raw = """{"traces":[]}""")))
        db.close()
        db = PickupDb(RuntimeEnvironment.getApplication())
        val row = db.parcels("member").single()
        assertEquals("小茶壶", row.purchase.items.single().name)
        assertTrue(db.parcels().all { it.note == "送人" && it.coverId == row.coverId })
        assertArrayEquals(image, db.readCover(row.coverId))
        assertTrue(db.saveAppearance(station.key, "", resetCover = true))
        assertTrue(db.parcels().all { it.note.isEmpty() && it.coverId.isEmpty() })
        assertNull(db.readCover(row.coverId))
        db.saveAppearance(order.key, "换图", image)
        val newCover = db.parcels().first().coverId
        db.dismissParcel(order.key)
        assertNull(db.readCover(newCover))
    }

    @Test fun stationReplyIsRecheckedAfterManualActionOrDelete() {
        db.upsertParcels(listOf(order))
        assertFalse(db.applyStationResult(order.key, station.copy(trackingNo = "WRONG00018")))
        assertTrue(db.applyStationResult(order.key, station))
        assertEquals(station.pickupCode, db.parcels().single().pickupCode)
        db.updateParcelStatus(order.key, "已取件")
        assertFalse(db.applyStationResult(order.key, station))
        db.dismissParcel(order.key)
        assertFalse(db.applyStationResult(order.key, station))
        assertTrue(db.parcels().isEmpty())
    }

    @Test fun credentialAliasDoesNotReturnOnFutureWritesOrCollideAcrossPlatforms() {
        for (u in listOf("h5_demo", "user")) {
            db.upsertCredential(Apps.PDD, u, "synthetic_fixture", "test", now)
            db.upsertAccount(Apps.PDD, u, "示例", "", now)
        }
        db.upsertAccount(Apps.CAINIAO, "cn:user", "示例", "", now)
        db.upsertAccount(Apps.PDD, "h5_demo", "", "", now)
        assertEquals(2, db.accounts().map { it.selectionKey }.distinct().size)
        assertEquals("user", db.credentials(Apps.PDD).single().uid)
        db.deleteAccount(Apps.PDD, "user")
        db.upsertAccount(Apps.PDD, "h5_demo", "", "", now)
        assertEquals("h5_demo", db.accounts().single { it.app == Apps.PDD }.uid)
    }
    @Test fun noDoubleCountingIdenticalWritesOrFilteredHistory() {
        val old = station.copy(key = "old", updatedAt = now - 100 * ParcelTime.DAY_MS)
        assertEquals(0, db.upsertParcels(listOf(old)))
        assertEquals(1, db.upsertParcels(listOf(order, order.copy(key = "second"))))
        assertEquals(0, db.upsertParcels(listOf(order, order)))
        assertEquals(1, db.parcels().size)
    }

    @Test fun sameLabelAndPhoneTailCannotCollapseDistinctOwnersOrReplaceSplitOrders() {
        for (id in listOf("member", "other")) {
            db.upsertAccount(Apps.PDD, id, "示例", "****0000", now)
            db.upsertParcels(listOf(order.copy(accountUid = id), order.copy(accountUid = id, trackingNo = "TEST000000109")))
        }
        assertEquals(2, db.accounts().size)
        assertEquals(4, db.parcels().size)
        assertTrue(db.accounts().all { it.parcelCount == 2 })
    }
}
