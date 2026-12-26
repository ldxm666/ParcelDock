package com.crola.pickup

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import com.crola.pickup.live.LiveNotificationSupport
import com.crola.pickup.model.*
import com.crola.pickup.store.PickupDb
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "sw360dp-w360dp-h800dp-mdpi")
class V105DetailTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun detailCanQueryEditAndSaveWithoutOpeningALogin() {
        val app = RuntimeEnvironment.getApplication()
        val db = PickupDb.get(app)
        db.setConfig("auto_fetch", "0")
        val p = Parcel("test", Apps.PDD, "u", "", "", trackingNo = "TEST0000011", status = "已签收",
            updatedAt = System.currentTimeMillis(), purchase = Purchase("拼多多", listOf(Goods("山茶杯", "蓝色", 2))))
        db.upsertParcels(listOf(p))
        val intent = Intent(app, MainActivity::class.java).putExtra(LiveNotificationSupport.EXTRA_OPEN_PARCEL_KEY, p.key)
        ActivityScenario.launch<MainActivity>(intent).use {
            ui.waitUntil(12000) { ui.onAllNodes(hasText("编辑备注和封面")).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("用菜鸟查取件码").performScrollTo().performClick()
            ui.waitUntil(6000) { ui.onAllNodes(hasText("在模块内登录菜鸟 / 淘宝")).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("复制运单号并打开菜鸟").assertDoesNotExist()
            ui.onNodeWithText("在淘宝「菜鸟包裹」查件").assertDoesNotExist()
            ui.onNodeWithText("加入菜鸟并查码").assertDoesNotExist()
            ui.onNodeWithText("粘贴取件通知").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("蓝色   × 2").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("编辑备注和封面").performScrollTo().performClick()
            ui.onNodeWithText("从相册选择").performScrollTo().assertIsDisplayed()
            ui.onNode(hasSetTextAction() and hasText("快递备注")).performTextInput("示例备注")
            ui.onNodeWithText("保存").performScrollTo().performClick()
            ui.waitUntil(6000) { db.parcels().single().note == "示例备注" }
            assertEquals("山茶杯", db.parcels().single().purchase.items.single().name)
        }
    }
}
