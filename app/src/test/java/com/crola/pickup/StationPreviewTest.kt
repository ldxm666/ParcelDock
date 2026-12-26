package com.crola.pickup

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import com.crola.pickup.capture.CapturedStationActivity
import com.crola.pickup.store.PickupDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "sw411dp-w411dp-h891dp-mdpi")
class StationPreviewTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun capturePreviewShowsTheCapturedBarsEvenWhenAnOverrideExists() {
        val app = RuntimeEnvironment.getApplication()
        val db = PickupDb.get(app)
        val deadline = System.currentTimeMillis() + 60_000
        val scanned = "CS80" + "0".repeat(15) + "A"
        val typed = "CS80" + "0".repeat(15) + "M"
        val online = "CS10" + "0".repeat(15) + "B"
        assertTrue(db.saveCainiaoCode(typed, deadline, "manual"))
        assertTrue(db.saveCainiaoCode(scanned, deadline, "screen_barcode"))
        assertTrue(db.saveCainiaoCode(online, deadline, "broker"))
        val intent = CapturedStationActivity.intent(app, deadline)
        assertEquals(setOf("capture_deadline"), intent.extras!!.keySet())
        ActivityScenario.launch<CapturedStationActivity>(intent).use {
            ui.waitUntil(5_000) { ui.onAllNodes(hasText(scanned)).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("菜鸟原码").assertIsDisplayed()
            ui.onNodeWithText(scanned).assertIsDisplayed()
            ui.onNodeWithText(typed).assertDoesNotExist()
            ui.onNodeWithText(online).assertDoesNotExist()
        }
    }
}
