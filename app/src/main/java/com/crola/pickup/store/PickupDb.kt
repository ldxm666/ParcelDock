package com.crola.pickup.store

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.core.CainiaoFacts
import com.crola.pickup.core.PddFacts
import com.crola.pickup.core.StationMatch
import com.crola.pickup.model.Purchase
import com.crola.pickup.model.AccountInfo
import com.crola.pickup.model.Apps
import com.crola.pickup.model.CainiaoStationCode
import com.crola.pickup.model.ModuleConfig
import com.crola.pickup.model.Parcel

data class CredentialRow(
    val app: String,
    val uid: String,
    val token: String,
    val kind: String,
    val updatedAt: Long,
    val label: String,
)

data class AccountRow(
    val app: String,
    val uid: String,
    val label: String,
    val phone: String,
    val lastSeen: Long,
    val parcelCount: Int,
) {
    val selectionKey: String get() = "$app|$uid"
}

data class ScreenIngestItem(
    val key: String,
    val pickupCode: String,
    val trackingNo: String = "",
    val status: String,
    val matchedExisting: Boolean,
)

data class ScreenIngestResult(
    val inserted: Int,
    val updated: Int,
    val unchanged: Int = 0,
    val items: List<ScreenIngestItem>,
)

/**
 * Module-app side storage. Lives in the module app process; hooked apps write to it
 * through [StoreProvider]. Single SQLite DB is also read directly by the UI.
 */
class PickupDb(private val ctx: Context) : SQLiteOpenHelper(ctx, NAME, null, VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS accounts(
                app TEXT NOT NULL, uid TEXT NOT NULL, label TEXT NOT NULL DEFAULT '',
                phone TEXT NOT NULL DEFAULT '', last_seen INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(app, uid))"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS parcels(
                pkey TEXT NOT NULL PRIMARY KEY, app TEXT NOT NULL, account_uid TEXT NOT NULL DEFAULT '',
                account_label TEXT NOT NULL DEFAULT '', pickup_code TEXT NOT NULL DEFAULT '',
                barcode TEXT NOT NULL DEFAULT '',
                code_type TEXT NOT NULL DEFAULT '', station TEXT NOT NULL DEFAULT '',
                address TEXT NOT NULL DEFAULT '', carrier TEXT NOT NULL DEFAULT '',
                tracking_no TEXT NOT NULL DEFAULT '', phone_tail TEXT NOT NULL DEFAULT '',
                shelf TEXT NOT NULL DEFAULT '', status TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL DEFAULT 0, raw TEXT NOT NULL DEFAULT '')"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_parcels_account ON parcels(app, account_uid, updated_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS credentials(
                app TEXT NOT NULL, uid TEXT NOT NULL, token TEXT NOT NULL DEFAULT '',
                kind TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(app, uid))"""
        )
        db.execSQL("CREATE TABLE IF NOT EXISTS config(k TEXT NOT NULL PRIMARY KEY, v TEXT NOT NULL DEFAULT '')")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS dismissed_parcels(
                token TEXT NOT NULL PRIMARY KEY,
                dismissed_at INTEGER NOT NULL DEFAULT 0)"""
        )
        db.execSQL("INSERT OR IGNORE INTO config(k, v) VALUES('guard_phone', '')")
        db.execSQL("INSERT OR IGNORE INTO config(k, v) VALUES('auto_fetch', '1')")
        installV12(db)
        CainiaoViews.install(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 12) installV12(db)
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE parcels ADD COLUMN barcode TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 3) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS credentials(
                    app TEXT NOT NULL, uid TEXT NOT NULL, token TEXT NOT NULL DEFAULT '',
                    kind TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(app, uid))"""
            )
        }
        if (oldVersion < 4) {
            backfillStatus(db)
        }
        if (oldVersion < 5) {
            // Earlier scanner stored PDD's numeric shipping_status ("20") as status; that is a
            // shipping code, not "已取件". Clear numeric statuses and re-derive from raw.
            try {
                db.execSQL("UPDATE parcels SET status = '' WHERE status GLOB '[0-9]*'")
            } catch (_: Throwable) {
            }
            backfillStatus(db)
        }
        if (oldVersion < 6) {
            dedupeParcels(db)
        }
        if (oldVersion < 7) {
            clearHotlineTails(db)
        }
        if (oldVersion < 8) {
            cleanupPollutionV8(db)
        }
        if (oldVersion < 9) {
            cleanupDuplicatesV9(db)
        }
        if (oldVersion < 10) {
            upgradeDismissedAndPruneV10(db)
        }
        if (oldVersion < 11) {
            upgradeDedupeAndPruneV11(db)
        }
        if (oldVersion < 12) upgradeV12(db)
        if (oldVersion < 13) {
            CainiaoViews.install(db)
            if (oldVersion == 12) {
                for (p in loadAllForMatch(db)) {
                    val enriched = p.purchase.fill(Purchase.fromRaw(p.raw))
                    if (enriched != p.purchase) db.execSQL(
                        "UPDATE parcels SET purchase=? WHERE pkey=?", arrayOf(enriched.encode(), p.key))
                }
            }
            CainiaoViews.discover(db) { loadAllForMatch(db) }
        }
        if (oldVersion < 14) {
            // Earlier clients could store an OUT_CABINET trace as waiting, even with a stale code.
            for (row in loadAllForMatch(db)) {
                val fixed = PddFacts.normalize(row)
                if (fixed != row) db.execSQL("UPDATE parcels SET status=?,updated_at=? WHERE pkey=?",
                    arrayOf(fixed.status, fixed.updatedAt, fixed.key))
            }
            pruneExpiredInternal(db, System.currentTimeMillis())
        }
    }

    private fun installV12(db: SQLiteDatabase) {
        for (column in listOf("purchase", "note", "cover_id")) {
            db.execSQL("ALTER TABLE parcels ADD COLUMN $column TEXT NOT NULL DEFAULT ''")
        }
        db.execSQL("""CREATE TABLE account_aliases(app TEXT NOT NULL, alias TEXT NOT NULL,
            canonical TEXT NOT NULL, PRIMARY KEY(app,alias))""")
        db.execSQL("CREATE INDEX idx_waybill ON parcels(tracking_no COLLATE NOCASE,app,account_uid)")
        db.execSQL("CREATE TABLE parcel_covers(id TEXT PRIMARY KEY NOT NULL, image BLOB NOT NULL)")
        for (action in listOf("DELETE", "UPDATE OF cover_id")) {
            val name = action.substringBefore(" ")
            db.execSQL("""CREATE TRIGGER release_cover_$name AFTER $action ON parcels WHEN OLD.cover_id<>''
                BEGIN DELETE FROM parcel_covers WHERE id=OLD.cover_id
                AND NOT EXISTS (SELECT 1 FROM parcels WHERE cover_id=OLD.cover_id); END""")
        }
    }

    private fun upgradeV12(db: SQLiteDatabase) {
        val now = System.currentTimeMillis()
        for (p in loadAllForMatch(db)) {
            val resolved = CainiaoFacts.accepted(p, now)
            if (resolved == null) {
                // A metadata-only stub is not a permanent dismissal. A genuine later event can still arrive.
                val status = CainiaoFacts.status(p.raw, p.status, p.pickupCode)
                if (ParcelFields.collected(status)) {
                    recordDismissedInternal(db, p.key, p.app, p.trackingNo, p.pickupCode, now)
                }
                db.delete("parcels", "pkey=?", arrayOf(p.key))
                continue
            }
            val normalized = ParcelFields.tracking(p.trackingNo).ifBlank { p.trackingNo.trim().uppercase() }
            db.execSQL("UPDATE parcels SET tracking_no=?, purchase=?, status=?, updated_at=? WHERE pkey=?",
                arrayOf(normalized, Purchase.fromRaw(p.raw).encode(), resolved.status, resolved.updatedAt, p.key))
        }
        for (app in listOf(Apps.PDD, Apps.CAINIAO)) AccountDirectory.reconcile(db, app)
        foldDuplicateShipments(db)
        linkStationRows(db, now)
        pruneExpiredInternal(db, now)
    }

    private inline fun <T> write(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        return try {
            val result = block(db)
            db.setTransactionSuccessful()
            result
        } finally {
            db.endTransaction()
        }
    }

    private fun foldDuplicateShipments(db: SQLiteDatabase) {
        val groups = loadAllForMatch(db).groupBy { it.app to it.accountUid }
        for (rows in groups.values) {
            val tracked = rows.filter { it.trackingNo.isNotEmpty() }.groupBy { it.trackingNo.uppercase() }
            val groupsByWaybill = tracked.mapValues { it.value.toMutableList() }
            val noTrack = mutableListOf<MutableList<Parcel>>()
            for (p in rows.filter { it.trackingNo.isEmpty() && it.pickupCode.isNotEmpty() }) {
                val possible = groupsByWaybill.values.filter { group -> group.any { ParcelFields.compatible(it, p) } }
                val target = possible.singleOrNull() ?: noTrack.singleOrNull { group -> group.all { ParcelFields.compatible(it, p) } }
                if (target == null) noTrack.add(mutableListOf(p)) else target.add(p)
            }
            for (duplicates in groupsByWaybill.values + noTrack) {
                if (duplicates.size < 2) continue
                val keep = duplicates.first()
                fun nonEmpty(field: (Parcel) -> String) = duplicates.firstNotNullOfOrNull { field(it).ifBlank { null } }.orEmpty()
                val best = duplicates.maxBy { if (it.status == "已取件") 4 else statusRank(it.status, it.raw) }
                val cv = ContentValues().apply {
                    put("status", best.status)
                    put("raw", best.raw.ifBlank { nonEmpty { it.raw } })
                    put("updated_at", best.updatedAt)
                    put("pickup_code", nonEmpty { it.pickupCode })
                    put("code_type", nonEmpty { it.codeType })
                    put("carrier", nonEmpty { it.carrier })
                    put("barcode", nonEmpty { it.barcode })
                    put("station", nonEmpty { it.stationName })
                    put("address", nonEmpty { it.stationAddress })
                    put("shelf", nonEmpty { it.shelf })
                    put("phone_tail", nonEmpty { it.phoneTail })
                    put("account_label", nonEmpty { it.accountLabel })
                    put("purchase", duplicates.fold(Purchase()) { acc, row -> acc.fill(row.purchase) }.encode())
                    put("note", duplicates.map { it.note }.filter { it.isNotEmpty() }.distinct().joinToString(" · ").take(160))
                    put("cover_id", nonEmpty { it.coverId })
                }
                db.update("parcels", cv, "pkey=?", arrayOf(keep.key))
                for (other in duplicates.drop(1)) db.delete("parcels", "pkey=?", arrayOf(other.key))
            }
        }
    }

    /** A result from the one visible search must still match a unique, uncoded PDD source. */
    internal fun saveVisiblePickup(source: Parcel, code: String): Boolean = write { db ->
        val tn = ParcelFields.tracking(source.trackingNo)
        val current = com.crola.pickup.core.ImportPolicy.unique(loadAllForMatch(db), tn, System.currentTimeMillis())
            ?: return@write false
        if (current.key != source.key || current.accountUid != source.accountUid ||
            code.isBlank() || com.crola.pickup.core.ImportPolicy.labelledCode(tn, listOf("取件码 " + code)) != code
        ) return@write false
        writeConfirmed(db, current, tn, code)
    }

    /** Only the confirmed code is saved. Never store the notification or overwrite an existing code. */
    fun confirmNotice(key: String, trackingNo: String, code: String): Boolean = write { db ->
        val row = db.rawQuery("SELECT $COLUMNS FROM parcels WHERE pkey=?", arrayOf(key))
            .use { if (it.moveToFirst()) readParcel(it) else null } ?: return@write false
        writeConfirmed(db, row, ParcelFields.tracking(trackingNo), code)
    }

    private fun writeConfirmed(db: SQLiteDatabase, row: Parcel, tn: String, code: String): Boolean {
        val key = row.key
        val now = System.currentTimeMillis()
        if (!StationMatch.canQuery(row, now) || tn != ParcelFields.tracking(row.trackingNo) ||
            code.isBlank() || code != ParcelFields.noticeCode(code, tn) ||
            isBlockedByDismissedInternal(db, key, row.app, tn, code, now)) return false
        val cv = ContentValues().apply {
            put("pickup_code", code)
            put("code_type", "pickup_code")
            put("status", "待取件")
        }
        return db.update("parcels", cv, "pkey=? AND pickup_code=''", arrayOf(key)) == 1
    }

    /** Look up again inside the transaction so a response cannot undo a deletion or manual collection. */
    fun applyStationResult(key: String, result: Parcel): Boolean = write { db ->
        val current = db.rawQuery("SELECT $COLUMNS FROM parcels WHERE pkey=?", arrayOf(key))
            .use { if (it.moveToFirst()) readParcel(it) else null } ?: return@write false
        writeStationResult(db, current, result, System.currentTimeMillis())
    }

    private fun writeStationResult(db: SQLiteDatabase, p: Parcel, station: Parcel, now: Long): Boolean {
        val next = StationMatch.merge(p, station, now) ?: return false
        if (next.copy(updatedAt = p.updatedAt) == p) return false
        if (isBlockedByDismissedInternal(db, p.key, p.app, p.trackingNo, next.pickupCode, now)) return false
        val cv = ContentValues().apply {
            put("pickup_code", next.pickupCode)
            put("code_type", next.codeType)
            put("station", next.stationName)
            put("address", next.stationAddress)
            put("carrier", next.carrier)
            put("shelf", next.shelf)
            put("status", next.status)
            put("updated_at", next.updatedAt)
        }
        return db.update("parcels", cv, "pkey=?", arrayOf(p.key)) == 1
    }

    /** Source rows remain available to their own account filters. Enrich only exact, unambiguous waybills. */
    private fun linkStationRows(db: SQLiteDatabase, now: Long) {
        val all = db.rawQuery("""SELECT $COLUMNS FROM parcels WHERE tracking_no<>'' AND app IN ('pdd','cainiao')
            AND tracking_no COLLATE NOCASE IN (SELECT tracking_no FROM parcels WHERE tracking_no<>''
            AND app IN ('pdd','cainiao') GROUP BY tracking_no COLLATE NOCASE HAVING COUNT(DISTINCT app)=2)""", null)
            .use { c -> buildList { while (c.moveToNext()) add(readParcel(c)) } }
        for (rows in all.groupBy { it.trackingNo.uppercase() }.values) {
            val order = rows.singleOrNull { it.app == Apps.PDD } ?: continue
            val station = rows.singleOrNull { it.app == Apps.CAINIAO } ?: continue
            if (order.phoneTail.isNotBlank() && station.phoneTail.isNotBlank() && order.phoneTail != station.phoneTail) continue
            writeStationResult(db, order, station, now)
            if (order.note.isNotEmpty() || order.coverId.isNotEmpty() || station.note.isNotEmpty() || station.coverId.isNotEmpty()) {
                db.execSQL("""UPDATE parcels SET note=CASE WHEN note='' THEN ? ELSE note END,
                    cover_id=CASE WHEN cover_id='' THEN ? ELSE cover_id END WHERE pkey IN (?,?)""",
                    arrayOf(order.note.ifEmpty { station.note }, order.coverId.ifEmpty { station.coverId }, order.key, station.key))
            }
        }
    }

    /** Custom images are small re-encoded JPEGs, never external paths or picker grants. */
    fun saveAppearance(key: String, note: String, image: ByteArray? = null, resetCover: Boolean = false): Boolean = write { db ->
        val target = db.rawQuery("SELECT $COLUMNS FROM parcels WHERE pkey=?", arrayOf(key))
            .use { if (it.moveToFirst()) readParcel(it) else null } ?: return@write false
        val matches = if (target.trackingNo.isEmpty()) listOf(target)
            else loadAllForMatch(db).filter { it.trackingNo.equals(target.trackingNo, true) &&
                (it.phoneTail.isBlank() || target.phoneTail.isBlank() || it.phoneTail == target.phoneTail) }
        val links = CainiaoViews.read(db).filter { it.joined }.associate { it.hook to it.web }
        val owners = matches.map { p ->
            p.app to if (p.app == Apps.CAINIAO) links[p.accountUid] ?: p.accountUid else p.accountUid
        }
        val keys = if (owners.distinctBy { it.first }.size == owners.distinct().size) matches else listOf(target)
        val cv = ContentValues().apply { put("note", note.trim().take(160)) }
        when {
            image != null -> {
                require(image.size in 1..262144)
                val id = java.util.UUID.randomUUID().toString()
                db.execSQL("INSERT INTO parcel_covers(id,image) VALUES(?,?)", arrayOf(id, image))
                cv.put("cover_id", id)
            }
            resetCover -> cv.put("cover_id", "")
        }
        keys.forEach { db.update("parcels", cv, "pkey=?", arrayOf(it.key)) }
        true
    }

    fun readCover(id: String): ByteArray? =
        readableDatabase.rawQuery("SELECT image FROM parcel_covers WHERE id=?", arrayOf(id))
            .use { if (it.moveToFirst()) it.getBlob(0) else null }



    /**
     * DB v11 upgrade:
     * - Repairs updated_at from Cainiao logisticsGmtModified / signedDate so stale signed rows prune cleanly.
     * - Propagates picked/signed status across apps sharing the same tracking_no.
     * - Re-runs tracking/pickup-code deduplication and 3-day picked / 30-day retention prune.
     */
    private fun upgradeDedupeAndPruneV11(db: SQLiteDatabase) {
        try {
            val all = loadAllForMatch(db)
            val pickedTracks = HashSet<String>()
            for (p in all) {
                if (statusRank(p.status, p.raw) == 3 && p.trackingNo.isNotBlank()) {
                    pickedTracks.add(p.trackingNo.trim().uppercase())
                }
                val realTs = ParcelTime.eventTimeMs(p.raw, p.key, fallbackTs = p.updatedAt)
                if (realTs > 0L && realTs < p.updatedAt - ParcelTime.DAY_MS) {
                    db.execSQL("UPDATE parcels SET updated_at = ? WHERE pkey = ?", arrayOf(realTs, p.key))
                }
            }
            for (tn in pickedTracks) {
                db.execSQL(
                    "UPDATE parcels SET status = '已签收' WHERE tracking_no = ? COLLATE NOCASE " +
                        "AND status NOT LIKE '%已取%' AND status NOT LIKE '%已签收%' AND UPPER(status) <> 'SIGN'",
                    arrayOf(tn),
                )
            }
            dedupeParcels(db)
            dedupeByPickupCode(db)
            pruneExpiredInternal(db, System.currentTimeMillis())
        } catch (_: Throwable) {
        }
    }

    /**
     * DB v10 upgrade:
     * - Creates `dismissed_parcels` tombstone table so manually cleaned or 3-day-expired picked-up
     *   parcels are never auto-imported again (unless a parcel is unpicked/unsigned).
     * - Runs initial retention prune (3-day picked-up cutoff + 30-day general cutoff).
     */
    private fun upgradeDismissedAndPruneV10(db: SQLiteDatabase) {
        try {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS dismissed_parcels(
                    token TEXT NOT NULL PRIMARY KEY,
                    dismissed_at INTEGER NOT NULL DEFAULT 0)"""
            )
            pruneExpiredInternal(db, System.currentTimeMillis())
        } catch (_: Throwable) {
        }
    }

    /**
     * DB v9 cleanup:
     * 1. Move station names misclassified into `carrier` (e.g. PDD CabinetInfo.companyName) into `station`.
     * 2. Deduplicate rows sharing the same (app, account_uid, normalized pickup_code) when at least one row
     *    has an empty tracking_no (eliminates PDD CabinetInfo tracking-less duplicates like 206-3-7009).
     * 3. Clear any station `contactPhone` accidentally recorded as a PDD account's own phone.
     */
    private fun cleanupDuplicatesV9(db: SQLiteDatabase) {
        try {
            // 1. Move station-like carrier text into station.
            val fixCarrier = ArrayList<Triple<String, String, String>>()
            db.rawQuery("SELECT pkey, station, carrier FROM parcels WHERE carrier <> ''", null).use { c ->
                while (c.moveToNext()) {
                    val key = c.getString(0)
                    val stn = c.getString(1)
                    val car = c.getString(2)
                    if (isStationLikeName(car)) {
                        fixCarrier.add(Triple(key, stn.ifEmpty { car }, ""))
                    }
                }
            }
            for ((key, newStn, newCar) in fixCarrier) {
                db.execSQL(
                    "UPDATE parcels SET station = ?, carrier = ? WHERE pkey = ?",
                    arrayOf(newStn, newCar, key),
                )
            }

            // 2. Deduplicate by tracking_no AND by normalized pickup_code (when tracking-less dup exists).
            dedupeParcels(db)
            dedupeByPickupCode(db)

            // 3. Clear station contactPhone mistakenly stored as a PDD account phone.
            val pddAccounts = ArrayList<Pair<String, String>>()
            db.rawQuery("SELECT uid, phone FROM accounts WHERE app = 'pdd' AND phone <> ''", null).use { c ->
                while (c.moveToNext()) pddAccounts.add(c.getString(0) to c.getString(1))
            }
            for ((uid, phone) in pddAccounts) {
                val isStationContact = db.rawQuery(
                    "SELECT 1 FROM parcels WHERE app = 'pdd' AND raw LIKE ? LIMIT 1",
                    arrayOf("%\"contactPhone\":\"$phone\"%"),
                ).use { it.moveToFirst() }
                if (isStationContact) {
                    db.execSQL("UPDATE accounts SET phone = '' WHERE app = 'pdd' AND uid = ?", arrayOf(uid))
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** Collapse rows in the same (app, account_uid) that share a normalized pickup_code when one lacks tracking_no. */
    private fun dedupeByPickupCode(db: SQLiteDatabase) {
        try {
            val all = loadAllForMatch(db)
            val byGroup = LinkedHashMap<String, MutableList<Parcel>>()
            for (p in all) {
                val norm = normalizeCode(p.pickupCode)
                if (norm.isEmpty()) continue
                val gKey = "${p.app}|${p.accountUid}|$norm"
                byGroup.getOrPut(gKey) { ArrayList() }.add(p)
            }
            for ((_, group) in byGroup) {
                if (group.size < 2) continue
                // Sort canonical winner first: has trackingNo > pdd: key > picked status > latest ts.
                group.sortWith(
                    compareByDescending<Parcel> { it.trackingNo.isNotEmpty() }
                        .thenByDescending { it.key.startsWith("pdd:") }
                        .thenByDescending { statusRank(it.status, it.raw) }
                        .thenByDescending { it.updatedAt }
                )
                val keep = group[0]
                var curCode = keep.pickupCode
                var curBarcode = keep.barcode
                var curCodeType = keep.codeType
                var curStation = keep.stationName
                var curAddr = keep.stationAddress
                var curCarrier = if (isStationLikeName(keep.carrier)) "" else keep.carrier
                var curPhone = keep.phoneTail
                var curShelf = keep.shelf
                var curStatus = keep.status
                var curRaw = keep.raw
                var curTs = keep.updatedAt
                var curLabel = keep.accountLabel
                val toDelete = ArrayList<String>()

                for (i in 1 until group.size) {
                    val other = group[i]
                    // Only merge if at least one lacks trackingNo OR both have the same trackingNo.
                    val sameTrack = keep.trackingNo.isEmpty() || other.trackingNo.isEmpty() ||
                        keep.trackingNo.equals(other.trackingNo, ignoreCase = true)
                    if (!sameTrack) continue
                    if (curCode.isEmpty()) curCode = other.pickupCode
                    if (curBarcode.isEmpty()) curBarcode = other.barcode
                    if (curCodeType.isEmpty()) curCodeType = other.codeType
                    if (curStation.isEmpty()) curStation = other.stationName.ifEmpty {
                        if (isStationLikeName(other.carrier)) other.carrier else ""
                    }
                    if (curAddr.isEmpty()) curAddr = other.stationAddress
                    if (curCarrier.isEmpty() && !isStationLikeName(other.carrier)) curCarrier = other.carrier
                    if (curPhone.isEmpty()) curPhone = other.phoneTail
                    if (curShelf.isEmpty()) curShelf = other.shelf
                    curStatus = mergeAuthoritativeStatus(curStatus, other.status, curRaw, other.raw)
                    curRaw = pickRicherRaw(curRaw, other.raw)
                    curTs = maxOf(curTs, other.updatedAt)
                    if (curLabel.isEmpty()) curLabel = other.accountLabel
                    toDelete.add(other.key)
                }
                if (toDelete.isNotEmpty()) {
                    val cv = ContentValues().apply {
                        put("pickup_code", curCode)
                        put("barcode", curBarcode)
                        put("code_type", curCodeType)
                        put("station", curStation)
                        put("address", curAddr)
                        put("carrier", curCarrier)
                        put("phone_tail", curPhone)
                        put("shelf", curShelf)
                        put("status", curStatus)
                        put("raw", curRaw)
                        put("account_label", curLabel)
                        put("updated_at", curTs)
                    }
                    db.update("parcels", cv, "pkey = ?", arrayOf(keep.key))
                    for (dk in toDelete) {
                        db.delete("parcels", "pkey = ?", arrayOf(dk))
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun isStationLikeName(name: String): Boolean {
        val t = name.trim()
        if (t.isEmpty()) return false
        return listOf("驿站", "快递柜", "丰巢", "多多", "兔喜", "妈妈驿站", "快递超市", "快递点", "自提", "代收", "收发室", "门卫")
            .any { t.contains(it) }
    }

    /**
     * DB v8 cleanup: removes phantom "phone:*" accounts, bare historical PDD order-list rows
     * (numeric status="4" without pickup/station/traces), Cainiao search-box echoes ("inputText"),
     * fixes remaining completed order status="4" -> "已签收", strips residential addresses from
     * station-less rows, and deduplicates by (app, account_uid, tracking_no).
     */
    private fun cleanupPollutionV8(db: SQLiteDatabase) {
        try {
            // 1. Drop phantom phone:* / unknown accounts and reassign any real parcels they hold.
            val realPddUid = db.rawQuery(
                "SELECT uid FROM accounts WHERE app = 'pdd' AND uid NOT LIKE 'phone:%' AND uid <> 'unknown' ORDER BY last_seen DESC LIMIT 1",
                null,
            ).use { if (it.moveToFirst()) it.getString(0) else "" }
            if (realPddUid.isNotEmpty()) {
                db.execSQL(
                    "UPDATE parcels SET account_uid = ? WHERE app = 'pdd' AND (account_uid LIKE 'phone:%' OR account_uid = 'unknown')",
                    arrayOf(realPddUid),
                )
            } else {
                db.execSQL("DELETE FROM parcels WHERE account_uid LIKE 'phone:%' OR account_uid = 'unknown'")
            }
            db.execSQL("DELETE FROM accounts WHERE uid LIKE 'phone:%' OR uid = 'unknown'")

            // 2. Delete bare historical PDD order-list pollution rows (non-standalone sha1 keys with
            //    order_goods/order_amount, no pickup_code, no station, no logistics traces).
            db.execSQL(
                "DELETE FROM parcels WHERE app = 'pdd' AND pkey NOT LIKE 'pdd:%' " +
                    "AND pickup_code = '' AND station = '' " +
                    "AND (raw LIKE '%\"order_goods\"%' OR raw LIKE '%\"order_amount\"%' OR raw LIKE '%\"combined_order_status\"%') " +
                    "AND raw NOT LIKE '%\"traces\"%'",
            )

            // 3. Delete Cainiao search-input echo rows.
            db.execSQL(
                "DELETE FROM parcels WHERE app = 'cainiao' AND pickup_code = '' AND station = '' AND status = '' " +
                    "AND raw LIKE '%\"inputText\"%'",
            )

            // 4. Repair any kept PDD row whose status was overwritten by numeric "4" (completed order)
            //    or other numeric status codes.
            db.execSQL(
                "UPDATE parcels SET status = '已签收' WHERE app = 'pdd' AND status = '4' " +
                    "AND (raw LIKE '%\"combined_order_status\":4,%' OR raw LIKE '%\"combined_order_status\":4}%' " +
                    "OR raw LIKE '%\"shipping_status\":2,%' OR raw LIKE '%\"shipping_status\":2}%')",
            )
            db.execSQL("UPDATE parcels SET status = '' WHERE status GLOB '[0-9]*'")
            backfillStatus(db)

            // 5. Clear home delivery addresses mistakenly stored as station address when no station exists.
            db.execSQL(
                "UPDATE parcels SET address = '' WHERE station = '' AND address LIKE '%省%市%' " +
                    "AND address NOT LIKE '%驿站%' AND address NOT LIKE '%快递柜%' AND address NOT LIKE '%丰巢%' " +
                    "AND address NOT LIKE '%菜鸟%' AND address NOT LIKE '%多多%' AND address NOT LIKE '%兔喜%' " +
                    "AND address NOT LIKE '%自提%' AND address NOT LIKE '%代收%'",
            )

            // 6. Collapse any remaining duplicate rows for the same (app, account_uid, tracking_no).
            dedupeParcels(db)
        } catch (_: Throwable) {
        }
    }

    /** Earlier builds stored courier hotlines (95546/95554...) as phone tails; drop those. */
    private fun clearHotlineTails(db: SQLiteDatabase) {
        try {
            val updates = ArrayList<Pair<String, String>>()
            db.rawQuery("SELECT pkey, phone_tail, raw FROM parcels WHERE phone_tail <> ''", null).use { c ->
                while (c.moveToNext()) {
                    val key = c.getString(0)
                    val tail = c.getString(1)
                    val raw = c.getString(2) ?: ""
                    val m = Regex("\"phone\"\\s*:\\s*\"([0-9]{4,8})\"").find(raw)
                    if (m != null && m.groupValues[1].takeLast(4) == tail) {
                        updates.add(key to "")
                    }
                }
            }
            for ((key, tail) in updates) {
                db.execSQL("UPDATE parcels SET phone_tail = ? WHERE pkey = ?", arrayOf(tail, key))
            }
        } catch (_: Throwable) {
        }
    }

    /** Collapse rows that share (app, account, tracking number), keeping the richest fields. */
    private fun dedupeParcels(db: SQLiteDatabase) {
        try {
            val groups = ArrayList<Array<String>>()
            db.rawQuery(
                "SELECT app, account_uid, tracking_no FROM parcels WHERE tracking_no <> '' " +
                    "GROUP BY app, account_uid, tracking_no HAVING COUNT(*) > 1",
                null,
            ).use { c ->
                while (c.moveToNext()) groups.add(arrayOf(c.getString(0), c.getString(1), c.getString(2)))
            }
            for (g in groups) {
                val rows = ArrayList<Array<String>>()
                db.rawQuery(
                    "SELECT pkey, pickup_code, barcode, code_type, station, address, carrier, phone_tail, " +
                        "shelf, status, raw, updated_at FROM parcels WHERE app = ? AND account_uid = ? AND tracking_no = ? " +
                        "ORDER BY (CASE WHEN pickup_code <> '' THEN 1 ELSE 0 END) DESC, length(raw) DESC, updated_at DESC",
                    g,
                ).use { c ->
                    while (c.moveToNext()) {
                        rows.add(arrayOf(c.getString(0), c.getString(1), c.getString(2), c.getString(3),
                            c.getString(4), c.getString(5), c.getString(6), c.getString(7),
                            c.getString(8), c.getString(9), c.getString(10), c.getLong(11).toString()))
                    }
                }
                if (rows.size < 2) continue
                val keep = rows[0]
                for (i in 1 until rows.size) {
                    val other = rows[i]
                    val cv = ContentValues()
                    fun pick(idx: Int, col: String) {
                        if (keep[idx].isEmpty() && other[idx].isNotEmpty()) cv.put(col, other[idx])
                    }
                    pick(1, "pickup_code"); pick(2, "barcode"); pick(3, "code_type"); pick(4, "station")
                    pick(5, "address"); pick(6, "carrier"); pick(7, "phone_tail"); pick(8, "shelf")
                    pick(9, "status")
                    if (keep[10].isEmpty() && other[10].isNotEmpty()) cv.put("raw", other[10])
                    val ts = maxOf(keep[11].toLongOrNull() ?: 0L, other[11].toLongOrNull() ?: 0L)
                    cv.put("updated_at", ts)
                    if (cv.size() > 0) db.update("parcels", cv, "pkey = ?", arrayOf(keep[0]))
                    db.delete("parcels", "pkey = ?", arrayOf(other[0]))
                }
            }
        } catch (_: Throwable) {
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        try {
            db.enableWriteAheadLogging()
        } catch (_: Throwable) {
        }
    }

    /** Older captures missed Cainiao's logisticStatus; recover a readable status from raw JSON. */
    private fun backfillStatus(db: SQLiteDatabase) {
        try {
            val updates = ArrayList<Pair<String, String>>()
            db.rawQuery("SELECT pkey, raw FROM parcels WHERE status = ''", null).use { c ->
                while (c.moveToNext()) {
                    val raw = c.getString(1) ?: continue
                    val st = RawStatus.statusFromRaw(raw)
                    if (st.isNotEmpty()) updates.add(c.getString(0) to st)
                }
            }
            for ((key, st) in updates) {
                db.execSQL("UPDATE parcels SET status = ? WHERE pkey = ?", arrayOf(st, key))
            }
        } catch (_: Throwable) {
        }
    }



    fun upsertAccount(app: String, uid: String, label: String, phone: String, now: Long) = write { db ->
        val normUid = AccountDirectory.resolve(db, app, uid)
        db.execSQL("INSERT OR IGNORE INTO accounts(app,uid,label,phone,last_seen) VALUES(?,?,?,?,?)",
            arrayOf(app, normUid, label, phone, now))
        db.execSQL("""UPDATE accounts SET label=CASE WHEN ?<>'' THEN ? ELSE label END,
            phone=CASE WHEN ?<>'' THEN ? ELSE phone END, last_seen=MAX(last_seen,?) WHERE app=? AND uid=?""",
            arrayOf(label, label, phone, phone, now, app, normUid))
        if (AccountDirectory.reconcile(db, app)) foldDuplicateShipments(db)
    }

    fun upsertCredential(app: String, uid: String, token: String, kind: String, now: Long) = write { db ->
        val normUid = AccountDirectory.resolve(db, app, uid)
        db.execSQL("INSERT OR REPLACE INTO credentials(app,uid,token,kind,updated_at) VALUES(?,?,?,?,?)",
            arrayOf(app, normUid, token, kind, now))
        if (AccountDirectory.reconcile(db, app)) foldDuplicateShipments(db)
        if (app == Apps.CAINIAO) CainiaoViews.discover(db) { loadAllForMatch(db) }
    }

    fun cainiaoViews(): List<CainiaoView> = CainiaoViews.read(readableDatabase)

    fun setJoined(pair: CainiaoView, joined: Boolean) = write { db ->
        db.execSQL("UPDATE cainiao_views SET joined=? WHERE web_uid=? AND hook_uid=?",
            arrayOf(if (joined) 1 else 0, pair.web, pair.hook))
    }

    fun credentials(app: String): List<CredentialRow> {
        val out = ArrayList<CredentialRow>()
        readableDatabase.rawQuery(
            "SELECT c.app, c.uid, c.token, c.kind, c.updated_at, " +
                "COALESCE((SELECT label FROM accounts a WHERE a.app = c.app AND a.uid = c.uid), '') AS label " +
                "FROM credentials c WHERE c.app = ? ORDER BY c.updated_at DESC",
            arrayOf(app),
        ).use {
            while (it.moveToNext()) {
                out.add(CredentialRow(it.getString(0), it.getString(1), it.getString(2), it.getString(3), it.getLong(4), it.getString(5)))
            }
        }
        return out
    }

    fun deleteCredential(app: String, uid: String) {
        writableDatabase.delete("credentials", "app = ? AND uid = ?", arrayOf(app, uid))
    }

    /** Re-point rows from [fromUid] to [toUid], then drop the old account row. */
    fun mergeAccount(app: String, fromUid: String, toUid: String) = write { db ->
        val target = AccountDirectory.resolve(db, app, toUid)
        AccountDirectory.move(db, app, fromUid, target)
        foldDuplicateShipments(db)
    }

    fun upsertParcels(parcels: List<Parcel>): Int {
        if (parcels.isEmpty()) return 0
        val db = writableDatabase
        val changes = linkedSetOf<String>()
        db.beginTransaction()
        try {
            val touched = mutableSetOf<String>()
            for (incoming in parcels) {
                val accepted = CainiaoFacts.accepted(PddFacts.normalize(incoming), System.currentTimeMillis()) ?: continue
                val p = accepted.copy(
                    trackingNo = ParcelFields.tracking(accepted.trackingNo).ifEmpty { accepted.trackingNo.trim().uppercase() },
                    purchase = if (accepted.purchase.isEmpty) Purchase.fromRaw(accepted.raw) else accepted.purchase,
                )
                val normUid = AccountDirectory.resolve(db, p.app, p.accountUid)
                val shipment = ParcelFields.tracking(p.trackingNo).ifEmpty { p.key }
                touched += p.app
                val incStation = p.stationName.ifEmpty { if (isStationLikeName(p.carrier)) p.carrier else "" }
                val incCarrier = if (isStationLikeName(p.carrier)) "" else p.carrier
                val normCode = normalizeCode(p.pickupCode)
                val now = System.currentTimeMillis()
                val incRank = statusRank(p.status, p.raw)
                val crossAppPicked = p.trackingNo.isNotEmpty() && isPickedElsewhereInternal(db, p.trackingNo)
                val effectiveIncRank = if (crossAppPicked) 3 else incRank
                val incIsPicked = effectiveIncRank == 3
                val incIsReady = !incIsPicked && (effectiveIncRank == 2 || p.pickupCode.isNotEmpty())
                val effectiveIncStatus = if (crossAppPicked && incRank < 3) "已签收" else p.status

                // Tombstone gate: a dismissed/picked-up waybill number or exact parcel key is NEVER
                // resurrected by stale sync/Hook/OCR echoes (even if another app still reports 待取件/运输中).
                // Tracking-less pickup-code echoes are also blocked for CODE_TOMBSTONE_MS (14 days).
                if (isBlockedByDismissedInternal(db, p.key, p.app, p.trackingNo, p.pickupCode, now)) {
                    continue
                }

                // Retention gate: skip picked-up parcels older than 3 days, and non-ready parcels older than 30 days.
                if (ParcelTime.shouldSkipIncoming(p, isPicked = incIsPicked, isReady = incIsReady, now = now)) {
                    if (incIsPicked) recordDismissedInternal(db, p.key, p.app, p.trackingNo, p.pickupCode, now)
                    continue
                }

                // Match existing rows by:
                // 1) exact pkey, OR
                // 2) same (app, account_uid, tracking_no) when tracking_no is non-empty, OR
                // 3) same (app, account_uid, normalized pickup_code) when at least one side lacks tracking_no
                //    (catches tracking-less captures like PDD /api/express/cabinet/{orderSn} & CabinetSendInfo).
                val matches = ArrayList<Parcel>()
                val seenKeys = HashSet<String>()
                var insertKey = p.key
                fun addMatch(row: Parcel) {
                    val untrackedConflict = (row.trackingNo.isEmpty() || p.trackingNo.isEmpty()) &&
                        row.pickupCode.isNotEmpty() && p.pickupCode.isNotEmpty() && (
                            row.stationName.isNotEmpty() && incStation.isNotEmpty() && row.stationName != incStation ||
                            row.phoneTail.isNotEmpty() && p.phoneTail.isNotEmpty() && row.phoneTail != p.phoneTail
                        )
                    if (row.app != p.app || row.accountUid != normUid ||
                        untrackedConflict ||
                        (row.trackingNo.isNotEmpty() && p.trackingNo.isNotEmpty() &&
                            !row.trackingNo.equals(p.trackingNo, ignoreCase = true))
                    ) {
                        // Split shipments can share an order key but not a waybill.
                        if (row.key == p.key) {
                            val suffix = p.trackingNo.ifEmpty { "$normCode|$incStation|${p.phoneTail}" }
                            insertKey = "${p.key}|${p.app}|$normUid|$suffix"
                        }
                        return
                    }
                    if (seenKeys.add(row.key)) matches.add(row)
                }
                val cols = COLUMNS
                if (p.trackingNo.isNotEmpty()) {
                    db.rawQuery(
                        "SELECT $cols FROM parcels WHERE pkey = ? OR (app = ? AND account_uid = ? AND tracking_no = ? COLLATE NOCASE)",
                        arrayOf(p.key, p.app, normUid, p.trackingNo),
                    ).use { c -> while (c.moveToNext()) addMatch(readParcel(c)) }
                } else {
                    db.rawQuery(
                        "SELECT $cols FROM parcels WHERE pkey = ? OR pkey = ?",
                        arrayOf(p.key, "${p.key}|${p.app}|$normUid|$normCode|$incStation|${p.phoneTail}"),
                    ).use { c -> while (c.moveToNext()) addMatch(readParcel(c)) }
                }
                if (normCode.isNotEmpty()) {
                    db.rawQuery(
                        "SELECT $cols FROM parcels WHERE app = ? AND account_uid = ? AND pickup_code <> ''",
                        arrayOf(p.app, normUid),
                    ).use { c ->
                        val candidates = ArrayList<Parcel>()
                        while (c.moveToNext()) {
                            val row = readParcel(c)
                            if (normalizeCode(row.pickupCode) == normCode && ParcelFields.compatible(p, row)) candidates.add(row)
                        }
                        // Fold all compatible rows when they represent a single physical shipment
                        // (at most one distinct non-empty waybill); never collapse split shipments.
                        val distinctTracks = candidates.mapNotNull { it.trackingNo.trim().uppercase().ifEmpty { null } }.distinct()
                        if (candidates.size == 1 || (candidates.size > 1 && distinctTracks.size <= 1)) {
                            for (cand in candidates) addMatch(cand)
                        }
                    }
                }
                if (matches.isNotEmpty()) {
                    // Canonical surviving row: prefer one with trackingNo, then pdd: key, then highest status rank.
                    matches.sortWith(
                        compareByDescending<Parcel> { it.trackingNo.isNotEmpty() }
                            .thenByDescending { it.key.startsWith("pdd:") }
                            .thenByDescending { statusRank(it.status, it.raw) }
                            .thenByDescending { it.updatedAt }
                    )
                    val primary = matches[0]
                    val keepKey = primary.key
                    var curTrack = primary.trackingNo
                    var curCode = primary.pickupCode
                    var curBarcode = primary.barcode
                    var curCodeType = primary.codeType
                    var curStation = primary.stationName.ifEmpty { if (isStationLikeName(primary.carrier)) primary.carrier else "" }
                    var curAddr = primary.stationAddress
                    var curCarrier = if (isStationLikeName(primary.carrier)) "" else primary.carrier
                    var curPhone = primary.phoneTail
                    var curShelf = primary.shelf
                    var curStatus = primary.status
                    var curRaw = primary.raw
                    var curTs = primary.updatedAt
                    var curLabel = primary.accountLabel
                    var goods = primary.purchase
                    var note = primary.note
                    var cover = primary.coverId

                    // Fold any extra duplicate rows before applying the incoming update.
                    for (i in 1 until matches.size) {
                        val dup = matches[i]
                        goods = goods.fill(dup.purchase)
                        if (note.isEmpty()) note = dup.note
                        if (cover.isEmpty()) cover = dup.coverId
                        if (curTrack.isEmpty()) curTrack = dup.trackingNo
                        if (curCode.isEmpty()) curCode = dup.pickupCode
                        if (curBarcode.isEmpty()) curBarcode = dup.barcode
                        if (curCodeType.isEmpty()) curCodeType = dup.codeType
                        if (curStation.isEmpty()) curStation = dup.stationName.ifEmpty { if (isStationLikeName(dup.carrier)) dup.carrier else "" }
                        if (curAddr.isEmpty()) curAddr = dup.stationAddress
                        if (curCarrier.isEmpty() && !isStationLikeName(dup.carrier)) curCarrier = dup.carrier
                        if (curPhone.isEmpty()) curPhone = dup.phoneTail
                        if (curShelf.isEmpty()) curShelf = dup.shelf
                        curStatus = mergeAuthoritativeStatus(curStatus, dup.status, curRaw, dup.raw)
                        curRaw = pickRicherRaw(curRaw, dup.raw)
                        curTs = maxOf(curTs, dup.updatedAt)
                        if (curLabel.isEmpty()) curLabel = dup.accountLabel
                    }

                    val mergedStatus = when {
                        curStatus == "已取件" -> curStatus
                        p.app == Apps.PDD && StationMatch.tentative(p) && curCode.isNotEmpty() &&
                            ParcelFields.awaitingPickup(curStatus) -> curStatus
                        else -> mergeAuthoritativeStatus(curStatus, effectiveIncStatus, curRaw, p.raw)
                    }
                    val mergedRaw = pickRicherRaw(curRaw, p.raw)
                    val mergedRank = statusRank(mergedStatus, mergedRaw)
                    val nextTrack = p.trackingNo.ifEmpty { curTrack }
                    if (mergedRank == 3 && isBlockedByDismissedInternal(db, keepKey, p.app, nextTrack, p.pickupCode.ifEmpty { curCode }, now)) {
                        // Existing row became picked while tombstoned -> drop it cleanly.
                        for (m in matches) db.delete("parcels", "pkey = ?", arrayOf(m.key))
                        continue
                    }
                    val stale = p.updatedAt < curTs
                    goods = if (stale) goods.fill(p.purchase) else p.purchase.fill(goods)
                    val keepCode = p.pickupCode.isEmpty() || stale && curCode.isNotEmpty()
                    val nextCode = if (keepCode) curCode else p.pickupCode
                    val nextBarcode = when {
                        p.barcode.isEmpty() -> curBarcode
                        curBarcode.isNotEmpty() && curBarcode != curTrack && (stale || p.barcode == nextTrack) -> curBarcode
                        else -> p.barcode
                    }
                    val nextCodeType = if (keepCode && curCodeType.isNotEmpty()) curCodeType else p.codeType.ifEmpty { curCodeType }
                    val nextStation = incStation.ifEmpty { curStation }
                    val nextAddr = p.stationAddress.ifEmpty { curAddr }
                    val nextCarrier = incCarrier.ifEmpty { curCarrier }
                    val nextPhone = p.phoneTail.ifEmpty { curPhone }
                    val nextShelf = p.shelf.ifEmpty { curShelf }
                    val nextLabel = p.accountLabel.ifEmpty { curLabel }
                    val fieldsChanged = matches.size > 1 || goods != primary.purchase ||
                        nextTrack != primary.trackingNo ||
                        nextCode != primary.pickupCode ||
                        nextBarcode != primary.barcode ||
                        nextCodeType != primary.codeType ||
                        nextLabel != primary.accountLabel ||
                        nextStation != primary.stationName ||
                        nextAddr != primary.stationAddress ||
                        nextCarrier != primary.carrier ||
                        nextPhone != primary.phoneTail ||
                        nextShelf != primary.shelf ||
                        mergedStatus != primary.status
                    // If a tracking-less cabinet echo matches an already-complete row with zero new info,
                    // keep the original updated_at so old picked-up parcels don't jump to the top.
                    val nextTs = if ((!fieldsChanged && (p.trackingNo.isEmpty() && primary.trackingNo.isNotEmpty() ||
                            ParcelTime.eventTimeMs(p.raw) == 0L)) ||
                            (mergedRank == 3 && curStatus == "已取件")) {
                        curTs
                    } else {
                        maxOf(p.updatedAt, curTs)
                    }
                    if (fieldsChanged || nextTs != curTs || mergedRaw != primary.raw) {
                        val cv = ContentValues().apply {
                            put("purchase", goods.encode())
                            put("note", note)
                            put("cover_id", cover)
                            put("tracking_no", nextTrack)
                            put("pickup_code", nextCode)
                            put("barcode", nextBarcode)
                            put("code_type", nextCodeType)
                            put("station", nextStation)
                            put("address", nextAddr)
                            put("carrier", nextCarrier)
                            put("phone_tail", nextPhone)
                            put("shelf", nextShelf)
                            put("status", mergedStatus)
                            put("raw", mergedRaw)
                            put("account_label", nextLabel)
                            put("updated_at", nextTs)
                        }
                        db.update("parcels", cv, "pkey = ?", arrayOf(keepKey))
                        changes += shipment
                    }
                    for (i in 1 until matches.size) {
                        db.delete("parcels", "pkey = ?", arrayOf(matches[i].key))
                    }
                    if (mergedRank == 3 && nextTrack.isNotEmpty() &&
                        !StationMatch.tentative(p.copy(status = mergedStatus, pickupCode = nextCode, raw = mergedRaw))) {
                        propagatePickedAcrossAppsInternal(db, nextTrack, mergedStatus.ifEmpty { "已签收" })
                    }
                    reconcileScreenRows(db, keepKey, p.app)
                    continue
                }
                val cleanStatus = sanitizeNumericStatus(effectiveIncStatus, p.raw)
                val cv = ContentValues().apply {
                    put("purchase", p.purchase.encode())
                    put("pkey", insertKey)
                    put("app", p.app)
                    put("account_uid", normUid)
                    put("account_label", p.accountLabel)
                    put("pickup_code", p.pickupCode)
                    put("barcode", p.barcode)
                    put("code_type", p.codeType)
                    put("station", incStation)
                    put("address", p.stationAddress)
                    put("carrier", incCarrier)
                    put("tracking_no", p.trackingNo)
                    put("phone_tail", p.phoneTail)
                    put("shelf", p.shelf)
                    put("status", cleanStatus)
                    put("updated_at", p.updatedAt)
                    put("raw", p.raw)
                }
                db.insertOrThrow("parcels", null, cv)
                changes += shipment
                if (incIsPicked && p.trackingNo.isNotEmpty() && !StationMatch.tentative(p)) {
                    propagatePickedAcrossAppsInternal(db, p.trackingNo, cleanStatus.ifEmpty { "已签收" })
                }
                reconcileScreenRows(db, insertKey, p.app)
            }
            for (app in touched) {
                if (AccountDirectory.reconcile(db, app)) foldDuplicateShipments(db)
            }
            if (Apps.CAINIAO in touched) CainiaoViews.discover(db) { loadAllForMatch(db) }
            if (Apps.PDD in touched || Apps.CAINIAO in touched) linkStationRows(db, System.currentTimeMillis())
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return changes.size
    }

    private fun sanitizeNumericStatus(status: String, raw: String): String {
        val t = status.trim()
        if (t.isEmpty()) return ""
        if (t.all { it.isDigit() }) {
            if (t == "4" && RawStatus.isCompletedOrderRaw(raw)) {
                return "已签收"
            }
            return ""
        }
        return t
    }

    /** Lifecycle rank: UNKNOWN(0) < TRANSIT(1) < READY(2) < PICKED(3). Syncs never walk backwards. */
    private fun statusRank(status: String, raw: String): Int {
        val s = sanitizeNumericStatus(status, raw)
        if (isPickedStatus(s)) return 3
        if (ParcelFields.awaitingPickup(s) || s.contains("已到站") ||
            s.contains("到达驿站") || s.contains("已入柜") || s.contains("在柜") || s.contains("到站")
        ) return 2
        if (s.isNotEmpty()) return 1
        if (RawStatus.isPickedRaw(raw)) return 3
        return 0
    }

    private fun mergeAuthoritativeStatus(
        existingStatus: String,
        incomingStatus: String,
        existingRaw: String,
        incomingRaw: String,
    ): String {
        val ex = sanitizeNumericStatus(existingStatus, existingRaw)
        val inc = sanitizeNumericStatus(incomingStatus, incomingRaw)
        val exRank = statusRank(ex, existingRaw)
        val incRank = statusRank(inc, incomingRaw)
        return when {
            incRank > exRank -> inc.ifEmpty { if (incRank == 3) "已签收" else ex }
            exRank > incRank -> ex.ifEmpty { if (exRank == 3) "已签收" else inc }
            inc.isNotEmpty() -> inc
            else -> ex
        }
    }

    /** Never overwrite a rich logistics/trace payload with a bare e-commerce order-list object. */
    private fun pickRicherRaw(existingRaw: String, incomingRaw: String): String {
        if (incomingRaw.isEmpty()) return existingRaw
        if (existingRaw.isEmpty()) return incomingRaw
        val exHasTrace = existingRaw.contains("\"traces\"") || existingRaw.contains("\"statusTag\"") ||
            existingRaw.contains("\"logisticStatus\"")
        val incHasTrace = incomingRaw.contains("\"traces\"") || incomingRaw.contains("\"statusTag\"") ||
            incomingRaw.contains("\"logisticStatus\"")
        val incIsBareOrder = (incomingRaw.contains("\"order_goods\"") || incomingRaw.contains("\"order_amount\"")) &&
            !incHasTrace
        if (exHasTrace && incIsBareOrder) return existingRaw
        return incomingRaw
    }

    /** Transfer missing fields before removing a matched OCR row in the same transaction. */
    private fun reconcileScreenRows(db: SQLiteDatabase, keepKey: String, app: String) {
        if (app == Apps.SCREEN) return
        val cols = COLUMNS
        val screens = db.rawQuery("SELECT $cols FROM parcels WHERE app = 'screen'", null).use { c ->
            buildList { while (c.moveToNext()) add(readParcel(c)) }
        }
        if (screens.isEmpty()) return
        val auth = db.rawQuery("SELECT $cols FROM parcels WHERE pkey = ?", arrayOf(keepKey)).use { c ->
            if (c.moveToFirst()) readParcel(c) else return
        }
        val matched = ParcelFields.matchingParcel(screens, auth) ?: return
        val cv = ContentValues()
        if (auth.note.isEmpty() && matched.note.isNotEmpty()) cv.put("note", matched.note)
        if (auth.coverId.isEmpty() && matched.coverId.isNotEmpty()) cv.put("cover_id", matched.coverId)
        if (auth.pickupCode.isEmpty() && matched.pickupCode.isNotEmpty()) cv.put("pickup_code", matched.pickupCode)
        if (auth.trackingNo.isEmpty() && matched.trackingNo.isNotEmpty()) cv.put("tracking_no", matched.trackingNo)
        if (auth.stationName.isEmpty() && matched.stationName.isNotEmpty()) cv.put("station", matched.stationName)
        if (auth.carrier.isEmpty() && matched.carrier.isNotEmpty()) cv.put("carrier", matched.carrier)
        if (auth.shelf.isEmpty() && matched.shelf.isNotEmpty()) cv.put("shelf", matched.shelf)
        if (cv.size() > 0) db.update("parcels", cv, "pkey = ?", arrayOf(keepKey))
        db.delete("parcels", "pkey = ? AND app = 'screen'", arrayOf(matched.key))
    }

    /**
     * Ingest parcels recognized from floating screen-capture OCR.
     * Matches existing PDD/Cainiao/Screen rows by trackingNo or normalized pickupCode so status
     * stays reconciled and duplicates are never created.
     */
    fun upsertScreenParcels(parcels: List<Parcel>): ScreenIngestResult {
        if (parcels.isEmpty()) return ScreenIngestResult(0, 0, 0, emptyList())
        val db = writableDatabase
        val now = System.currentTimeMillis()
        var inserted = 0
        var updated = 0
        var unchanged = 0
        val outItems = ArrayList<ScreenIngestItem>(parcels.size)
        db.beginTransaction()
        try {
            val allExisting = loadAllForMatch(db).toMutableList()
            var createdScreenRow = false
            for (p in parcels) {
                // Never re-insert an already-picked-up / dismissed parcel captured again from OCR.
                if (isBlockedByDismissedInternal(db, p.key, Apps.SCREEN, p.trackingNo, p.pickupCode, now)) {
                    unchanged++
                    outItems.add(
                        ScreenIngestItem(
                            key = p.key,
                            pickupCode = p.pickupCode,
                            trackingNo = p.trackingNo,
                            status = "已取件",
                            matchedExisting = true,
                        )
                    )
                    continue
                }
                val match = ParcelFields.matchingParcel(allExisting, p)
                if (match != null) {
                    val existingPicked = statusRank(match.status, match.raw) == 3
                    val mergedStatus = if (existingPicked) {
                        match.status.ifEmpty { "已取件" }
                    } else {
                        mergeScreenStatus(existing = match.status, incoming = p.status, incomingRaw = p.raw, existingApp = match.app)
                    }
                    val cv = ContentValues().apply {
                        if (!existingPicked && match.pickupCode.isEmpty() && p.pickupCode.isNotEmpty()) put("pickup_code", p.pickupCode)
                        if (match.stationName.isEmpty() && p.stationName.isNotEmpty()) put("station", p.stationName)
                        if (match.carrier.isEmpty() && p.carrier.isNotEmpty()) put("carrier", p.carrier)
                        if (match.trackingNo.isEmpty() && p.trackingNo.isNotEmpty()) put("tracking_no", p.trackingNo)
                        if (match.phoneTail.isEmpty() && p.phoneTail.isNotEmpty()) put("phone_tail", p.phoneTail)
                        if (match.shelf.isEmpty() && p.shelf.isNotEmpty()) put("shelf", p.shelf)
                        if (mergedStatus != match.status) put("status", mergedStatus)
                    }
                    if (cv.size() > 0) {
                        if (!existingPicked) cv.put("updated_at", maxOf(now, match.updatedAt))
                        db.update("parcels", cv, "pkey = ?", arrayOf(match.key))
                        allExisting[allExisting.indexOf(match)] = match.copy(
                            trackingNo = match.trackingNo.ifEmpty { p.trackingNo },
                            pickupCode = if (!existingPicked) match.pickupCode.ifEmpty { p.pickupCode } else match.pickupCode,
                            stationName = match.stationName.ifEmpty { p.stationName },
                            carrier = match.carrier.ifEmpty { p.carrier },
                            shelf = match.shelf.ifEmpty { p.shelf },
                            status = mergedStatus,
                        )
                        if (statusRank(mergedStatus, match.raw) == 3 && match.trackingNo.isNotEmpty()) {
                            propagatePickedAcrossAppsInternal(db, match.trackingNo, mergedStatus)
                        }
                        updated++
                    } else {
                        // Already recorded (or already picked up) — do not re-record or bump timestamp.
                        unchanged++
                    }
                    outItems.add(
                        ScreenIngestItem(
                            key = match.key,
                            pickupCode = p.pickupCode.ifEmpty { match.pickupCode },
                            trackingNo = p.trackingNo.ifEmpty { match.trackingNo },
                            status = mergedStatus.ifEmpty { p.status.ifEmpty { if (p.pickupCode.isNotEmpty() || match.pickupCode.isNotEmpty()) "待取件" else "运输中" } },
                            matchedExisting = true,
                        )
                    )
                } else {
                    createdScreenRow = true
                    val effectiveStatus = p.status.ifEmpty { if (p.pickupCode.isNotEmpty()) "待取件" else "运输中" }
                    val effectiveTs = if (p.updatedAt > 0L) p.updatedAt else now
                    val cv = ContentValues().apply {
                        put("pkey", p.key)
                        put("app", "screen")
                        put("account_uid", "screen:local")
                        put("account_label", "截屏识码")
                        put("pickup_code", p.pickupCode)
                        put("barcode", p.barcode)
                        put("code_type", p.codeType.ifEmpty { "screen_ocr" })
                        put("station", p.stationName)
                        put("address", p.stationAddress)
                        put("carrier", p.carrier)
                        put("tracking_no", p.trackingNo)
                        put("phone_tail", p.phoneTail)
                        put("shelf", p.shelf)
                        put("status", effectiveStatus)
                        put("updated_at", effectiveTs)
                        put("raw", p.raw)
                    }
                    db.insertWithOnConflict("parcels", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    allExisting.add(
                        p.copy(
                            app = "screen",
                            accountUid = "screen:local",
                            accountLabel = "截屏识码",
                            status = effectiveStatus,
                            updatedAt = effectiveTs,
                        )
                    )
                    inserted++
                    outItems.add(
                        ScreenIngestItem(
                            key = p.key,
                            pickupCode = p.pickupCode,
                            trackingNo = p.trackingNo,
                            status = effectiveStatus,
                            matchedExisting = false,
                        )
                    )
                }
            }
            if (createdScreenRow) {
                db.execSQL(
                    "INSERT OR IGNORE INTO accounts(app, uid, label, phone, last_seen) VALUES('screen','screen:local','截屏识码','',?)",
                    arrayOf(now),
                )
                db.execSQL(
                    "UPDATE accounts SET last_seen = ? WHERE app = 'screen' AND uid = 'screen:local'",
                    arrayOf(now),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return ScreenIngestResult(inserted = inserted, updated = updated, unchanged = unchanged, items = outItems)
    }

    private fun readParcel(it: android.database.Cursor): Parcel = Parcel(
        key = it.getString(0),
        app = it.getString(1),
        accountUid = it.getString(2),
        accountLabel = it.getString(3),
        pickupCode = it.getString(4),
        barcode = it.getString(5),
        codeType = it.getString(6),
        stationName = it.getString(7),
        stationAddress = it.getString(8),
        carrier = it.getString(9),
        trackingNo = it.getString(10),
        phoneTail = it.getString(11),
        shelf = it.getString(12),
        status = it.getString(13),
        updatedAt = it.getLong(14),
        raw = it.getString(15),
        purchase = Purchase.decode(it.getString(16)),
        note = it.getString(17),
        coverId = it.getString(18),
    )

    private fun loadAllForMatch(db: SQLiteDatabase): List<Parcel> {
        val out = ArrayList<Parcel>()
        val cols = COLUMNS
        db.rawQuery("SELECT $cols FROM parcels ORDER BY updated_at DESC", null).use { it ->
            while (it.moveToNext()) out.add(readParcel(it))
        }
        return out
    }

    private fun normalizeCode(code: String): String =
        code.filter { it.isLetterOrDigit() }.uppercase()

    private fun isPickedStatus(s: String): Boolean = ParcelFields.collected(s)

    private fun mergeScreenStatus(
        existing: String,
        incoming: String,
        incomingRaw: String,
        existingApp: String,
    ): String {
        val incExplicit = incomingRaw.contains("\"statusExplicit\":true")
        // Explicit "已取件" seen on screen always wins.
        if (isPickedStatus(incoming)) return incoming
        // If existing row from PDD/Cainiao is already picked up and OCR only defaulted to 待取件, keep picked.
        if (isPickedStatus(existing) && !incExplicit && existingApp != "screen") return existing
        if (incoming.isNotEmpty() && (incExplicit || existing.isEmpty())) return incoming
        return existing.ifEmpty { incoming }
    }

    fun updateParcelStatus(key: String, status: String) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val siblings = findSameShipmentRowsInternal(db, key)
            val cv = ContentValues().apply {
                put("status", status)
                put("updated_at", now)
            }
            if (siblings.isEmpty()) {
                db.update("parcels", cv, "pkey = ?", arrayOf(key))
            } else {
                val revertingFromPicked = !isPickedStatus(status)
                for (row in siblings) {
                    db.update("parcels", cv, "pkey = ?", arrayOf(row.key))
                    if (revertingFromPicked) {
                        clearDismissedInternal(db, row.key, row.app, row.trackingNo, row.pickupCode)
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Automatically cleans up:
     * 1. Picked-up / signed parcels older than 3 days (tombstoned so they won't auto-reimport).
     * 2. Non-waiting parcels older than 30 days (tombstoned if picked).
     * Returns number of rows removed.
     */
    fun pruneExpiredParcels(now: Long = System.currentTimeMillis()): Int {
        val db = writableDatabase
        var removed = 0
        db.beginTransaction()
        try {
            removed = pruneExpiredInternal(db, now)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return removed
    }

    private fun pruneExpiredInternal(db: SQLiteDatabase, now: Long): Int {
        var removed = 0
        val all = loadAllForMatch(db)
        for (p in all) {
            val rank = statusRank(p.status, p.raw)
            val isPicked = rank == 3
            val isReady = !isPicked && (rank == 2 || p.pickupCode.isNotEmpty())
            val eventTs = ParcelTime.retentionTime(p)
            val expiredPicked = isPicked && ParcelTime.isOlderThan(eventTs, ParcelTime.PICKED_RETENTION_MS, now)
            val expiredOld = !isReady && ParcelTime.isOlderThan(eventTs, ParcelTime.MAX_AGE_MS, now)
            if (expiredPicked || expiredOld ||
                (p.app == Apps.CAINIAO && ParcelTime.shouldSkipIncoming(p, isPicked, isReady, now))) {
                db.delete("parcels", "pkey = ?", arrayOf(p.key))
                recordDismissedInternal(db, p.key, p.app, p.trackingNo, p.pickupCode, now)
                removed++
            }
        }
        // Keep dismissed_parcels compact: drop tombstones older than 120 days.
        db.delete("dismissed_parcels", "dismissed_at < ?", arrayOf((now - 120L * ParcelTime.DAY_MS).toString()))
        if (removed > 0) cleanupEmptyScreenAccount(db)
        return removed
    }

    /**
     * Manually clears ALL picked-up / signed parcels and tombstones them so sync/Hook
     * will never automatically re-import them (unless a parcel is not picked/signed).
     */
    fun clearPickedParcels(): Int {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        var removed = 0
        db.beginTransaction()
        try {
            val all = loadAllForMatch(db)
            for (p in all) {
                if (statusRank(p.status, p.raw) == 3) {
                    db.delete("parcels", "pkey = ?", arrayOf(p.key))
                    recordDismissedInternal(db, p.key, p.app, p.trackingNo, p.pickupCode, now)
                    removed++
                }
            }
            if (removed > 0) cleanupEmptyScreenAccount(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return removed
    }

    /**
     * Deletes a parcel AND any cross-app sibling rows for the same shipment, and always
     * records tombstones so sync / Hook / screen OCR will never re-import it.
     */
    fun dismissParcel(key: String) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val siblings = findSameShipmentRowsInternal(db, key)
            if (siblings.isEmpty()) {
                db.delete("parcels", "pkey = ?", arrayOf(key))
                recordDismissedInternal(db, key, "", "", "", now)
            } else {
                for (row in siblings) {
                    db.delete("parcels", "pkey = ?", arrayOf(row.key))
                    recordDismissedInternal(db, row.key, row.app, row.trackingNo, row.pickupCode, now)
                }
            }
            cleanupEmptyScreenAccount(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Finds the target parcel plus any cross-app duplicates sharing the same waybill or compatible tracking-less code. */
    private fun findSameShipmentRowsInternal(db: SQLiteDatabase, key: String): List<Parcel> {
        val all = loadAllForMatch(db)
        val target = all.firstOrNull { it.key == key } ?: return emptyList()
        val out = ArrayList<Parcel>()
        out.add(target)
        val tn = target.trackingNo.trim()
        if (tn.isNotEmpty()) {
            for (r in all) {
                if (r.key != target.key && r.trackingNo.equals(tn, ignoreCase = true)) {
                    out.add(r)
                }
            }
        }
        val norm = normalizeCode(target.pickupCode)
        if (norm.isNotEmpty()) {
            val codeMatches = all.filter { r ->
                r.key != target.key &&
                    out.none { it.key == r.key } &&
                    normalizeCode(r.pickupCode) == norm &&
                    ParcelFields.compatible(target, r)
            }
            val distinctTracks = (out + codeMatches).mapNotNull { it.trackingNo.trim().uppercase().ifEmpty { null } }.distinct()
            if (distinctTracks.size <= 1) {
                out.addAll(codeMatches)
            }
        }
        return out
    }

    private fun isPickedElsewhereInternal(db: SQLiteDatabase, trackingNo: String): Boolean {
        val tn = trackingNo.trim()
        if (tn.isEmpty()) return false
        val cols = COLUMNS
        return db.rawQuery(
            "SELECT $cols FROM parcels WHERE tracking_no = ? COLLATE NOCASE",
            arrayOf(tn),
        ).use { c ->
            var picked = false
            while (c.moveToNext()) {
                val row = readParcel(c)
                if (statusRank(row.status, row.raw) == 3 && !StationMatch.tentative(row)) {
                    picked = true
                    break
                }
            }
            picked
        }
    }

    private fun propagatePickedAcrossAppsInternal(db: SQLiteDatabase, trackingNo: String, pickedStatus: String) {
        val tn = trackingNo.trim()
        if (tn.isEmpty()) return
        val label = if (isPickedStatus(pickedStatus)) pickedStatus else "已签收"
        db.rawQuery(
            "SELECT pkey, status, raw FROM parcels WHERE tracking_no = ? COLLATE NOCASE",
            arrayOf(tn),
        ).use { c ->
            val toUpdate = ArrayList<String>()
            while (c.moveToNext()) {
                if (statusRank(c.getString(1), c.getString(2)) < 3) {
                    toUpdate.add(c.getString(0))
                }
            }
            for (k in toUpdate) {
                db.execSQL("UPDATE parcels SET status = ? WHERE pkey = ?", arrayOf(label, k))
            }
        }
    }

    private fun dismissTokens(key: String, app: String, trackingNo: String, pickupCode: String): List<String> {
        val out = ArrayList<String>(4)
        if (key.isNotEmpty()) out.add("k:$key")
        val tn = trackingNo.trim().uppercase()
        if (tn.isNotEmpty()) out.add("t:$tn")
        val code = normalizeCode(pickupCode)
        if (code.isNotEmpty()) {
            out.add("c:$code")
            if (app.isNotEmpty()) out.add("c:$app:$code")
        }
        return out
    }

    private fun recordDismissedInternal(
        db: SQLiteDatabase,
        key: String,
        app: String,
        trackingNo: String,
        pickupCode: String,
        now: Long,
    ) {
        for (tok in dismissTokens(key, app, trackingNo, pickupCode)) {
            db.execSQL("INSERT OR REPLACE INTO dismissed_parcels(token, dismissed_at) VALUES(?, ?)", arrayOf(tok, now))
        }
    }

    private fun clearDismissedInternal(
        db: SQLiteDatabase,
        key: String,
        app: String,
        trackingNo: String,
        pickupCode: String,
    ) {
        for (tok in dismissTokens(key, app, trackingNo, pickupCode)) {
            db.delete("dismissed_parcels", "token = ?", arrayOf(tok))
        }
    }

    /**
     * Strict tombstone lookup:
     *  1. Exact parcel key (`k:...`) or waybill number (`t:...`) ALWAYS blocks re-import (never recycled).
     *  2. When [trackingNo] is empty, a cross-app pickup code (`c:...` or legacy `c:<app>:...`) blocks
     *     re-import for [CODE_TOMBSTONE_MS] (14 days) so stale tracking-less echoes never come back.
     */
    private fun isBlockedByDismissedInternal(
        db: SQLiteDatabase,
        key: String,
        app: String,
        trackingNo: String,
        pickupCode: String,
        now: Long,
    ): Boolean {
        val strong = ArrayList<String>(2)
        if (key.isNotEmpty()) strong.add("k:$key")
        val tn = trackingNo.trim().uppercase()
        if (tn.isNotEmpty()) strong.add("t:$tn")
        if (strong.isNotEmpty()) {
            val ph = strong.joinToString(",") { "?" }
            val hit = db.rawQuery(
                "SELECT 1 FROM dismissed_parcels WHERE token IN ($ph) LIMIT 1",
                strong.toTypedArray(),
            ).use { it.moveToFirst() }
            if (hit) return true
        }
        if (tn.isEmpty()) {
            val code = normalizeCode(pickupCode)
            if (code.isNotEmpty()) {
                val cutoff = (now - CODE_TOMBSTONE_MS).toString()
                val codeTokens = if (app.isNotEmpty()) arrayOf("c:$code", "c:$app:$code", cutoff)
                else arrayOf("c:$code", "c:$code", cutoff)
                val hit = db.rawQuery(
                    "SELECT 1 FROM dismissed_parcels WHERE token IN (?,?) AND dismissed_at >= ? LIMIT 1",
                    codeTokens,
                ).use { it.moveToFirst() }
                if (hit) return true
            }
        }
        return false
    }

    private fun isDismissedInternal(
        db: SQLiteDatabase,
        key: String,
        app: String,
        trackingNo: String,
        pickupCode: String,
    ): Boolean = isBlockedByDismissedInternal(db, key, app, trackingNo, pickupCode, System.currentTimeMillis())

    /** Public helper so standalone fetchers can skip extra detail HTTP calls for already-dismissed picked parcels. */
    fun isDismissed(key: String, app: String, trackingNo: String = "", pickupCode: String = ""): Boolean {
        return try {
            isDismissedInternal(readableDatabase, key, app, trackingNo, pickupCode)
        } catch (_: Throwable) {
            false
        }
    }

    private fun cleanupEmptyScreenAccount(db: SQLiteDatabase) {
        val screenLeft = db.rawQuery("SELECT COUNT(*) FROM parcels WHERE app = 'screen'", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }
        if (screenLeft == 0) {
            db.delete("accounts", "app = 'screen' AND uid = 'screen:local'", null)
        }
    }

    fun deleteParcel(key: String) = dismissParcel(key)

    fun accounts(): List<AccountRow> {
        val out = ArrayList<AccountRow>()
        val c = readableDatabase.rawQuery(
            "SELECT a.app, a.uid, a.label, a.phone, a.last_seen, " +
                "(SELECT COUNT(*) FROM parcels p WHERE p.app = a.app AND p.account_uid = a.uid) AS cnt " +
                "FROM accounts a ORDER BY a.last_seen DESC",
            null,
        )
        c.use {
            while (it.moveToNext()) {
                out.add(AccountRow(it.getString(0), it.getString(1), it.getString(2), it.getString(3), it.getLong(4), it.getInt(5)))
            }
        }
        return out
    }

    fun parcels(accountUid: String? = null): List<Parcel> {
        val cols = COLUMNS
        val c = if (accountUid == null) {
            readableDatabase.rawQuery("SELECT $cols FROM parcels ORDER BY updated_at DESC", null)
        } else {
            readableDatabase.rawQuery(
                "SELECT $cols FROM parcels WHERE account_uid = ? ORDER BY updated_at DESC",
                arrayOf(accountUid),
            )
        }
        val out = ArrayList<Parcel>(c.count.coerceAtLeast(0))
        c.use {
            while (it.moveToNext()) {
                out.add(readParcel(it))
            }
        }
        return out
    }

    fun config(): ModuleConfig {
        val map = HashMap<String, String>()
        readableDatabase.rawQuery("SELECT k, v FROM config", null).use {
            while (it.moveToNext()) map[it.getString(0)] = it.getString(1)
        }
        return ModuleConfig(
            guardPhone = map["guard_phone"] ?: "",
            autoFetch = (map["auto_fetch"] ?: "1") == "1",
            pddEtag = map["pdd_etag"] ?: "",
            pddLat = map["pdd_lat"] ?: "",
            cainiaoIdentityCode = map["cainiao_identity_code"] ?: "",
            cainiaoIdentityExpire = map["cainiao_identity_expire"] ?: "",
            cainiaoIdentityExpireAt = map["cainiao_identity_expire_at"]?.toLongOrNull() ?: 0L,
            cainiaoIdentitySource = map["cainiao_identity_source"].orEmpty(),
            cainiaoIdentityUid = map["cainiao_identity_uid"].orEmpty(),
            cainiaoCustomOutbound = map["cainiao_custom_outbound"] ?: "",
            cainiaoCustomExpireAt = map["cainiao_custom_expire_at"]?.toLongOrNull() ?: 0L,
            cainiaoCustomUid = map["cainiao_custom_uid"].orEmpty(),
            cainiaoScreenCode = map["cainiao_screen_code"].orEmpty(),
            cainiaoScreenExpireAt = map["cainiao_screen_expire_at"]?.toLongOrNull() ?: 0L,
            cainiaoTotpSeed = map["cainiao_totp_seed"].orEmpty(),
            cainiaoTotpSeedUid = map["cainiao_totp_seed_uid"].orEmpty(),
            pddIdentityCode = map["pdd_identity_code"] ?: "",
            pddIdentityExpireAt = map["pdd_identity_expire_at"]?.toLongOrNull() ?: 0L,
            pddOutboundCode = map["pdd_outbound_code"] ?: "",
        )
    }

    /** Keep the code, origin, account and deadline together. Never mirror codes into shared prefs. */
    fun saveCainiaoCode(code: String, until: Long, source: String, uid: String = ""): Boolean {
        val manual = source == "manual"
        if (manual) {
            if (code.isNotEmpty() && !CainiaoStationCode.acceptsManual(code)) return false
        } else if (!CainiaoStationCode.accepts(code, source)) return false
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            if (code.isNotEmpty() && until <= now) return false
            if (source.startsWith("h5_") && (uid.isBlank() || !db.rawQuery(
                    "SELECT 1 FROM credentials WHERE app = ? AND uid = ?",
                    arrayOf(Apps.CAINIAO, uid),
                ).use { it.moveToFirst() })
            ) return false
            if ((manual || source == "screen_barcode") && until > now + CainiaoStationCode.IMPORT_WINDOW_MS) return false
            fun put(key: String, value: String) {
                db.execSQL("INSERT OR REPLACE INTO config(k,v) VALUES(?,?)", arrayOf(key, value))
            }
            if (manual) {
                put("cainiao_custom_outbound", code)
                put("cainiao_custom_expire_at", if (code.isEmpty()) "" else until.toString())
                put("cainiao_custom_uid", if (code.isEmpty()) "" else uid)
            } else if (source == "screen_barcode") {
                // Reading the same bars twice must not restart the display window.
                if (getConfig("cainiao_screen_code") == code) {
                    val original = getConfig("cainiao_screen_expire_at").toLongOrNull() ?: return false
                    return original in (now + 1)..(now + CainiaoStationCode.IMPORT_WINDOW_MS)
                }
                put("cainiao_screen_code", code)
                put("cainiao_screen_expire_at", until.toString())
            } else {
                put("cainiao_identity_code", code)
                put("cainiao_identity_expire_at", until.toString())
                put("cainiao_identity_expire", until.toString())
                put("cainiao_identity_source", source)
                put("cainiao_identity_uid", uid)
            }
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    private fun clearCainiaoCodes(db: SQLiteDatabase) {
        db.delete("config", "k GLOB 'cainiao_identity_*' OR k GLOB 'cainiao_custom_*' OR k GLOB 'cainiao_screen_*' OR k GLOB 'cainiao_totp_*'", null)
    }

    fun getConfig(key: String): String {
        readableDatabase.rawQuery("SELECT v FROM config WHERE k = ?", arrayOf(key)).use {
            return if (it.moveToFirst()) it.getString(0) ?: "" else ""
        }
    }

    fun setConfig(key: String, value: String) {
        val db = writableDatabase
        db.execSQL("INSERT OR IGNORE INTO config(k, v) VALUES(?, '')", arrayOf(key))
        db.execSQL("UPDATE config SET v = ? WHERE k = ?", arrayOf(value, key))
        // Mirror non-secret / hook-needed config to SharedPreferences (xposedsharedprefs).
        // Never mirror Cainiao TOTP seeds or station identity codes into world-readable prefs;
        // also purge any legacy mirrored copy left by older builds.
        try {
            val sp = ctx.getSharedPreferences("pickup_cfg", Context.MODE_PRIVATE)
            if (key.startsWith("cainiao_totp_") || key.startsWith("cainiao_identity_")) {
                if (sp.contains(key)) sp.edit().remove(key).apply()
            } else {
                sp.edit().putString(key, value).apply()
            }
        } catch (_: Throwable) {
        }
    }

    fun deleteAccount(app: String, uid: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("account_aliases", "app=? AND (alias=? OR canonical=?)", arrayOf(app, uid, uid))
            db.delete("parcels", "app = ? AND account_uid = ?", arrayOf(app, uid))
            db.delete("accounts", "app = ? AND uid = ?", arrayOf(app, uid))
            if (app == Apps.CAINIAO && uid.removePrefix("cn:") != "web") {
                val cached = config()
                // The offline TOTP seed belongs to one account: drop it with that account too.
                if (cached.cainiaoIdentityUid.isEmpty() || cached.cainiaoIdentityUid == uid ||
                    cached.cainiaoCustomUid == uid ||
                    cached.cainiaoTotpSeedUid == uid || cached.cainiaoTotpSeedUid == uid.removePrefix("cn:")
                ) clearCainiaoCodes(db)
            }
            try {
                db.delete("credentials", "app = ? AND uid = ?", arrayOf(app, uid))
            } catch (_: Throwable) {
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("parcels", null, null)
            db.delete("accounts", null, null)
            db.delete("account_aliases", null, null)
            db.delete("parcel_covers", null, null)
            clearCainiaoCodes(db)
            try {
                db.delete("credentials", null, null)
            } catch (_: Throwable) {
            }
            try {
                db.delete("dismissed_parcels", null, null)
            } catch (_: Throwable) {
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun counts(): Pair<Int, Int> {
        val a = readableDatabase.rawQuery("SELECT COUNT(*) FROM accounts", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val p = readableDatabase.rawQuery("SELECT COUNT(*) FROM parcels", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        return a to p
    }

    companion object {
        const val NAME = "pickup.db"
        const val VERSION = 14
        private const val COLUMNS = "pkey, app, account_uid, account_label, pickup_code, barcode, code_type, " +
            "station, address, carrier, tracking_no, phone_tail, shelf, status, updated_at, raw, purchase, note, cover_id"
        private const val CODE_TOMBSTONE_MS = 14L * ParcelTime.DAY_MS

        @Volatile
        private var inst: PickupDb? = null


        fun get(ctx: Context): PickupDb {
            inst?.let { return it }
            synchronized(this) {
                inst?.let { return it }
                val db = PickupDb(ctx.applicationContext)
                inst = db
                return db
            }
        }
    }
}


private object RawStatus {
    private val ORDER_COMPLETED_RE = Regex(
        """\\?"(combined_order_status\\?"\s*:\s*4|shipping_status\\?"\s*:\s*2)(?:\D|$)""",
    )

    fun isCompletedOrderRaw(raw: String): Boolean {
        if (raw.isEmpty()) return false
        if (raw.contains("\"traces\"")) return false
        return (raw.contains("\"order_goods\"") || raw.contains("\"order_amount\"")) &&
            ORDER_COMPLETED_RE.containsMatchIn(raw)
    }

    fun isPickedRaw(raw: String): Boolean {
        if (raw.isEmpty()) return false
        if (raw.contains("\"logisticStatus\":\"SIGN\"", ignoreCase = true) ||
            raw.contains("\"logisticsStatus\":\"SIGN\"", ignoreCase = true) ||
            raw.contains("\"logisticStatus\":\"SIGNED\"", ignoreCase = true) ||
            raw.contains("\"logisticsStatus\":\"SIGNED\"", ignoreCase = true) ||
            raw.contains("\"logisticStatus\":\"PICKED\"", ignoreCase = true) ||
            raw.contains("\"actionCode\":\"STA_SIGN\"", ignoreCase = true) ||
            raw.contains("\"actionCode\":\"SH_SIGN\"", ignoreCase = true)
        ) return true
        if (raw.contains("\"statusTag\":\"已取件\"") || raw.contains("\"statusTag\":\"已签收\"") ||
            raw.contains("\"statusTag\":\"已取出\"") || raw.contains("\"statusTag\":\"已领取\"")
        ) return true
        if (isCompletedOrderRaw(raw)) return true
        return false
    }

    /** Map raw response fragments to a readable status when the JSON key was missed. */
    fun statusFromRaw(raw: String): String {
        val m = Regex("\\\"(?:logistics?Status|actionCode)\\\"\\s*:\\s*\\\"([A-Za-z_]+)\\\"").find(raw)
        if (m != null) {
            return when (m.groupValues[1].uppercase()) {
                "SIGN", "SIGNED", "STA_SIGN", "SH_SIGN", "RECEIVED" -> "已签收"
                "PICKED", "PICKED_UP", "PICKEDUP", "COLLECTED" -> "已取件"
                "DELIVERING", "DELIVERING_NODE", "TRANSPORT", "IN_TRANSIT" -> "运输中"
                "CREATED", "WAIT_PICKUP", "AGENT_SIGN", "STA_INBOUND", "SH_INBOUND" -> "待取件"
                else -> m.groupValues[1]
            }
        }
        val tag = Regex("\\\"statusTag\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"").find(raw)
        if (tag != null) {
            val t = tag.groupValues[1]
            if (t.isNotEmpty()) return t
        }
        if (isCompletedOrderRaw(raw)) {
            return "已签收"
        }
        return ""
    }
}
