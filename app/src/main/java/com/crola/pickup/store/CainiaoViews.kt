package com.crola.pickup.store

import android.database.sqlite.SQLiteDatabase
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel

/** A display preference. Neither UID may be used as the other's login or sync identity. */
data class CainiaoView(val web: String, val hook: String, val joined: Boolean = true)

internal object CainiaoViews {
    fun install(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE cainiao_views(web_uid TEXT PRIMARY KEY NOT NULL,
            hook_uid TEXT NOT NULL UNIQUE, joined INTEGER NOT NULL DEFAULT 1 CHECK(joined IN (0,1)),
            CHECK(web_uid<>hook_uid))""")
        db.execSQL("""CREATE TRIGGER forget_view AFTER DELETE ON accounts WHEN OLD.app='cainiao'
            BEGIN DELETE FROM cainiao_views WHERE OLD.uid=web_uid OR OLD.uid=hook_uid; END""")
    }

    fun read(db: SQLiteDatabase): List<CainiaoView> =
        db.rawQuery("SELECT web_uid,hook_uid,joined FROM cainiao_views", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(CainiaoView(cursor.getString(0), cursor.getString(1), cursor.getInt(2) == 1))
            }
        }

    // Both fields occur inside JSON-encoded strings on cards, including truncated legacy rows.
    private val orderField = Regex(""""orderCode"\s*:\s*"?([a-zA-Z0-9_-]{8,64})"?(?=\s*[,}])""")
    private val receiverField = Regex(""""receiverTel"\s*:\s*"?([+0-9* -]{7,24})"?(?=\s*[,}])""")
    private fun unique(field: Regex, s: String) =
        field.findAll(s).map { it.groupValues[1] }.distinct().singleOrNull().orEmpty()

    private fun matches(a: Parcel, b: Parcel): Boolean {
        if (a.accountUid == b.accountUid || a.stationName.isBlank() || a.stationName != b.stationName ||
            a.phoneTail.isNotEmpty() && b.phoneTail.isNotEmpty() && a.phoneTail != b.phoneTail ||
            a.pickupCode.isBlank() || a.pickupCode != b.pickupCode) return false
        val left = a.raw.replace("\\\"", "\"")
        val right = b.raw.replace("\\\"", "\"")
        val order = unique(orderField, left)
        val phone = unique(receiverField, left)
        return order.any(Char::isDigit) && order == unique(orderField, right) &&
            phone.count(Char::isDigit) >= 4 && phone == unique(receiverField, right)
    }

    /** Only a one-to-one pair with a full waybill, order, recipient, station and code in common.
     * Saved preferences survive parcel expiry and an explicit split is never auto-reversed. */
    fun discover(db: SQLiteDatabase, rows: () -> List<Parcel>) {
        val reserved = read(db).flatMap { listOf(it.web, it.hook) }.toSet()
        val channels = db.rawQuery("""SELECT a.uid, EXISTS(SELECT 1 FROM credentials c
            WHERE c.app=a.app AND c.uid=a.uid) FROM accounts a WHERE a.app='cainiao'""", null).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    val uid = c.getString(0)
                    if (uid !in reserved && uid.length >= 6 && uid.all(Char::isDigit)) put(uid, c.getInt(1) == 1)
                }
            }
        }
        if (true !in channels.values || false !in channels.values) return
        val candidates = rows().asSequence()
            .filter { it.app == Apps.CAINIAO && it.accountUid in channels && it.pickupCode.isNotEmpty() }
            .groupBy { ParcelFields.tracking(it.trackingNo) }
            .mapNotNull { (tn, group) ->
                if (tn.isEmpty() || group.size != 2) return@mapNotNull null
                val web = group.singleOrNull { channels[it.accountUid] == true } ?: return@mapNotNull null
                val hook = group.singleOrNull { channels[it.accountUid] == false } ?: return@mapNotNull null
                if (matches(web, hook)) CainiaoView(web.accountUid, hook.accountUid) else null
            }.distinct()
        val webCounts = candidates.groupingBy { it.web }.eachCount()
        val hookCounts = candidates.groupingBy { it.hook }.eachCount()
        for (pair in candidates) {
            if (webCounts[pair.web] == 1 && hookCounts[pair.hook] == 1) {
                db.execSQL("INSERT OR IGNORE INTO cainiao_views(web_uid,hook_uid) VALUES(?,?)", arrayOf(pair.web, pair.hook))
            }
        }
    }
}
