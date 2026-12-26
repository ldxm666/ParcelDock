package com.crola.pickup.service

import android.content.Intent
import android.net.Uri
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.core.PddFacts
import com.crola.pickup.core.StationMatch
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel

/** A public app link, opened only by a user tap. No Taobao module or extra permissions. */
internal object TaobaoParcels {
    private const val SEARCH = "taobao://slk_force_set_request=true&open?_ariver_appid=11509317&page=pages/search/search?mailNo="

    fun search(p: Parcel, now: Long): Intent? {
        if (!StationMatch.needsCode(p, now) || PddFacts.pickupEvent(p.raw) != null) return null
        val tn = ParcelFields.tracking(p.trackingNo)
        if (tn.length < 10) return null
        return Intent(Intent.ACTION_VIEW, Uri.parse(SEARCH + Uri.encode(tn))).setPackage(Apps.PKG_TAOBAO)
    }

    /** Do not confuse a richer Cainiao display card with the PDD row we need to update. */
    fun target(shown: Parcel, rows: List<Parcel>, now: Long): Parcel {
        if (shown.app != Apps.CAINIAO || !StationMatch.canQuery(shown, now)) return shown
        val tn = ParcelFields.tracking(shown.trackingNo)
        val order = rows.singleOrNull { it.app == Apps.PDD && ParcelFields.tracking(it.trackingNo) == tn }
            ?: return shown
        if (shown.phoneTail.isNotBlank() && order.phoneTail.isNotBlank() && shown.phoneTail != order.phoneTail) return shown
        return order.takeIf { StationMatch.needsCode(it, now) } ?: shown
    }
}
