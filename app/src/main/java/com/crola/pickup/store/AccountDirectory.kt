package com.crola.pickup.store

import android.database.sqlite.SQLiteDatabase
import com.crola.pickup.model.Apps

/** All mutations run inside the caller's write transaction. Never identify people by nickname or phone tail. */
internal object AccountDirectory {
    fun normalized(app: String, raw: String): String {
        val id = raw.trim()
        if (app !in setOf(Apps.PDD, Apps.CAINIAO)) return id
        val cleaned = id.removePrefix(if (app == Apps.CAINIAO) "cn:" else "pdd:").trim()
        return when {
            cleaned in setOf("", "unknown", "null", "0", "-1", "web") || cleaned.startsWith("phone:") -> "hook_default"
            else -> cleaned
        }
    }

    private fun provisional(uid: String) = uid == "hook_default" || uid.startsWith("h5_")

    fun resolve(db: SQLiteDatabase, app: String, raw: String): String {
        val id = normalized(app, raw)
        if (app != Apps.PDD && app != Apps.CAINIAO) return id
        return db.rawQuery("SELECT canonical FROM account_aliases WHERE app=? AND alias=?", arrayOf(app, id))
            .use { if (it.moveToFirst()) it.getString(0) else id }
    }

    private fun ids(db: SQLiteDatabase, sql: String, vararg args: String): List<String> =
        db.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    /** A temporary bucket can fold into one real owner, never two different owners. */
    fun reconcile(db: SQLiteDatabase, app: String): Boolean {
        if (app != Apps.PDD && app != Apps.CAINIAO) return false
        val storedIds = ids(db, """SELECT uid FROM accounts WHERE app=? UNION SELECT uid FROM credentials WHERE app=?
            UNION SELECT account_uid FROM parcels WHERE app=?""", app, app, app)
        var changed = false
        for (old in storedIds) {
            val canonical = resolve(db, app, old)
            if (old != canonical) {
                move(db, app, old, canonical)
                changed = true
            }
        }
        val current = storedIds.map { resolve(db, app, it) }.distinct()
        val real = current.filterNot(::provisional)
        for (old in current.filter(::provisional)) {
            val matches = ids(db, """
                SELECT b.account_uid FROM parcels a JOIN parcels b
                ON b.app=a.app AND b.tracking_no=a.tracking_no COLLATE NOCASE
                WHERE a.app=? AND a.account_uid=? AND LENGTH(a.tracking_no)>=6 AND a.account_uid<>b.account_uid
                AND a.tracking_no NOT GLOB '*[^0-9a-zA-Z-]*'
                AND (a.phone_tail='' OR b.phone_tail='' OR a.phone_tail=b.phone_tail)
                UNION SELECT b.uid FROM credentials a JOIN credentials b ON a.app=b.app AND a.token=b.token
                WHERE a.app=? AND a.uid=? AND a.token<>'' AND a.uid<>b.uid""", app, old, app, old)
                .filter { it in real }
            val owner = matches.singleOrNull() ?: if (old == "hook_default" && current.size == 2) real.singleOrNull() else null
            if (owner != null) {
                move(db, app, old, owner)
                changed = true
            }
        }
        return changed
    }

    fun move(db: SQLiteDatabase, app: String, old: String, target: String) {
        if (old == target || target.isBlank()) return
        val args = arrayOf(app, old)
        db.execSQL("""INSERT OR IGNORE INTO accounts(app,uid,label,phone,last_seen)
            SELECT app,?,label,phone,last_seen FROM accounts WHERE app=? AND uid=?""", arrayOf(target, app, old))
        db.execSQL("""UPDATE accounts SET
            label=COALESCE(NULLIF(label,''),(SELECT label FROM accounts WHERE app=? AND uid=?),''),
            phone=COALESCE(NULLIF(phone,''),(SELECT phone FROM accounts WHERE app=? AND uid=?),''),
            last_seen=MAX(last_seen,COALESCE((SELECT last_seen FROM accounts WHERE app=? AND uid=?),0))
            WHERE app=? AND uid=?""", arrayOf(app, old, app, old, app, old, app, target))
        db.execSQL("UPDATE parcels SET account_uid=? WHERE app=? AND account_uid=?", arrayOf(target, app, old))
        // Prefer a non-empty canonical login when there is a conflict. Do not leave a second sync job.
        db.execSQL("""INSERT OR IGNORE INTO credentials(app,uid,token,kind,updated_at)
            SELECT app,?,token,kind,updated_at FROM credentials WHERE app=? AND uid=?""", arrayOf(target, app, old))
        db.delete("credentials", "app=? AND uid=?", args)
        db.delete("accounts", "app=? AND uid=?", args)
        db.execSQL("UPDATE account_aliases SET canonical=? WHERE app=? AND canonical=?", arrayOf(target, app, old))
        // Generic placeholders may belong to the next account after switching. Never bind them permanently.
        if (old.startsWith("h5_") && !provisional(target)) {
            db.execSQL("INSERT OR REPLACE INTO account_aliases(app,alias,canonical) VALUES(?,?,?)", arrayOf(app, old, target))
        }
    }
}
