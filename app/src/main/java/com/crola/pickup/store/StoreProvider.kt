package com.crola.pickup.store

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle

/**
 * Module app's data endpoint.
 *
 * Only the module app itself and the two target packages may talk to it. The provider is
 * exported (hooked processes are different apps/uids) but every call is uid-checked.
 */
class StoreProvider : ContentProvider() {

    private lateinit var db: PickupDb

    override fun onCreate(): Boolean {
        db = PickupDb.get(requireNotNull(context))
        return true
    }

    private fun checkCaller() {
        if (!IngestHandler.allowedUid(Binder.getCallingUid(), requireNotNull(context))) {
            throw SecurityException("pickup store: caller uid ${Binder.getCallingUid()} is not allowed")
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        checkCaller()
        return when (method) {
            "ingest" -> ingest(extras)
            "config" -> config()
            "setConfig" -> setConfig(extras)
            else -> Bundle().apply { putBoolean("ok", false); putString("error", "unknown method $method") }
        }
    }

    private fun ingest(extras: Bundle?): Bundle =
        IngestHandler.handle(requireNotNull(context), extras?.getString("payload"))

    private fun config(): Bundle {
        val c = db.config()
        return Bundle().apply {
            putString("guardPhone", c.guardPhone)
            putBoolean("autoFetch", c.autoFetch)
        }
    }

    private fun setConfig(extras: Bundle?): Bundle {
        val key = extras?.getString("key")
        val value = extras?.getString("value")
        if (key != null && value != null && (key == "guard_phone" || key == "auto_fetch" || key == "pdd_login_result" || key == "pdd_sync_result" || key == "cainiao_mtop_result")) {
            db.setConfig(key, value)
            return Bundle().apply { putBoolean("ok", true) }
        }
        return Bundle().apply { putBoolean("ok", false) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        checkCaller()
        return when (uri.pathSegments.firstOrNull()) {
            "accounts" -> {
                val c = MatrixCursor(arrayOf("app", "uid", "label", "phone", "last_seen", "parcel_count"))
                db.accounts().forEach { c.addRow(arrayOf(it.app, it.uid, it.label, it.phone, it.lastSeen, it.parcelCount)) }
                c
            }
            "parcels" -> {
                val c = MatrixCursor(arrayOf("key", "app", "account_uid", "account_label", "pickup_code", "code_type", "station", "address", "carrier", "tracking_no", "phone_tail", "shelf", "status", "updated_at"))
                val filter = uri.getQueryParameter("uid")
                db.parcels(filter).forEach {
                    c.addRow(arrayOf(it.key, it.app, it.accountUid, it.accountLabel, it.pickupCode, it.codeType, it.stationName, it.stationAddress, it.carrier, it.trackingNo, it.phoneTail, it.shelf, it.status, it.updatedAt))
                }
                c
            }
            "config" -> {
                val c = MatrixCursor(arrayOf("k", "v"))
                val cfg = db.config()
                c.addRow(arrayOf("guard_phone", cfg.guardPhone))
                c.addRow(arrayOf("auto_fetch", if (cfg.autoFetch) "1" else "0"))
                c
            }
            else -> MatrixCursor(arrayOf("_id"))
        }
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.dir/vnd.io.github.ldxm666.parceldock"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
