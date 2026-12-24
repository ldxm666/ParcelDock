package com.crola.pickup

import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.standalone.douyin.DouyinAuth
import com.crola.pickup.standalone.douyin.DouyinCredential
import com.crola.pickup.standalone.douyin.DouyinFetcher
import com.crola.pickup.store.CredentialRow
import org.junit.Assert.*
import org.junit.Test

/** Local state transitions only. No network or WebView needed. */
class DouyinSyncTest {
    private val auth = DouyinAuth(emptyMap(), "", "local-a", "测试账号", true)
    private val parcel = Parcel("synthetic", Apps.DOUYIN, auth.uid, auth.label, "1-2-0034")
    private val saved = CredentialRow(
        Apps.DOUYIN, auth.uid, DouyinCredential.snapshot(mapOf("sessionid" to "local-test-only")),
        DouyinCredential.KIND_DOUYIN_COOKIE, 0L, auth.label,
    )

    @Test fun reuseTheFirstCompleteSavedAccountOnly() {
        val invalid = listOf(
            saved.copy(token = "{"), saved.copy(token = "{}"), saved.copy(uid = ""),
            saved.copy(app = Apps.CAINIAO), saved.copy(kind = "unrelated"),
        )
        assertNull(DouyinCredential.firstAvailable(invalid))
        assertEquals(auth.uid, DouyinCredential.firstAvailable(invalid + saved + saved.copy(uid = "second"))?.uid)
    }

    @Test fun noOrdersIsASuccessfulSync() {
        val result = DouyinFetcher.orderResult(auth, emptyList(), ordersRead = true, loginRequired = false)
        assertTrue(result.ok)
        assertFalse(result.needsRelogin)
        assertTrue(result.parcels.isEmpty())
    }

    @Test fun partialOrExpiredRequestsMustNotReportSuccess() {
        for (read in listOf(true, false)) {
            val result = DouyinFetcher.orderResult(auth, listOf(parcel), ordersRead = read, loginRequired = true)
            assertFalse(result.ok)
            assertTrue(result.needsRelogin)
            assertTrue(result.parcels.isEmpty())
        }
    }

    @Test fun networkFailureKeepsTheSelectedAccountForRetry() {
        val result = DouyinFetcher.orderResult(auth, listOf(parcel), ordersRead = false, loginRequired = false)
        assertFalse(result.ok)
        assertFalse(result.needsRelogin)
        assertSame(auth, result.auth)
        assertTrue(result.parcels.isEmpty())
    }

    @Test fun successfulSyncReturnsTheOriginalShipment() {
        val result = DouyinFetcher.orderResult(auth, listOf(parcel), ordersRead = true, loginRequired = false)
        assertTrue(result.ok)
        assertSame(parcel, result.parcels.single())
    }
}
