package com.crola.pickup

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import com.crola.pickup.standalone.StandaloneActivity
import com.crola.pickup.standalone.douyin.DouyinStandaloneActivity
import com.crola.pickup.standalone.pdd.PddStandaloneActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Offline layout checks. No platform account or real WebView sign-in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PddEntryScreenTest {
    @get:Rule val ui = createAndroidComposeRule<PddStandaloneActivity>()

    private fun verifyEntry(expected: String) {
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(expected))
        ui.onNodeWithText(expected).assertIsDisplayed()
    }

    @Test @Config(qualifiers = "sw411dp-w411dp-h891dp-mdpi")
    fun phoneLogin() = verifyEntry("网页登录")

    @Test @Config(qualifiers = "sw800dp-w1280dp-h800dp-land-mdpi")
    fun tabletLogin() = verifyEntry("平板网页登录")
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "sw411dp-w411dp-h891dp-mdpi")
class CainiaoEntryScreenTest {
    @get:Rule val ui = createAndroidComposeRule<StandaloneActivity>()

    @Test fun firstUseShowsLogin() {
        ui.waitUntil(5_000) { ui.onAllNodes(hasText("淘宝登录")).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("淘宝登录").assertIsDisplayed()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "sw411dp-w411dp-h891dp-mdpi")
class DouyinEntryScreenTest {
    @get:Rule val ui = createAndroidComposeRule<DouyinStandaloneActivity>()

    @Test fun firstUseShowsLogin() {
        ui.waitUntil(5_000) { ui.onAllNodes(hasText("抖音账号登录")).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("抖音账号登录").assertIsDisplayed()
    }
}
