package com.crola.pickup

import android.app.Activity
import android.content.Intent
import android.content.res.Resources
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.crola.pickup.core.CainiaoImportUi
import com.crola.pickup.core.ImportProtocol as Wire
import com.crola.pickup.model.Apps
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** A local in-memory fixture. No shipment, permission, login or external application is needed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ImportScreenTest {
    class Screen : Activity() {
        private var fixture: Resources? = null
        override fun getResources(): Resources = fixture ?: super.getResources()
        override fun getPackageName(): String = if (fixture == null) super.getPackageName() else Apps.PKG_CAINIAO
        override fun hasWindowFocus(): Boolean = true
        var searches = 0
        var adds = 0
        var submitted = ""
        fun showCode(code: String) {
            (result.parent as LinearLayout).addView(TextView(this).apply { text = "取件码：" + code })
        }
        lateinit var result: TextView
        lateinit var input: EditText

        @Suppress("DEPRECATION")
        fun show(initial: String) {
            val base = super.getResources()
            fixture = object : Resources(base.assets, base.displayMetrics, base.configuration) {
                override fun getIdentifier(name: String?, defType: String?, defPackage: String?): Int =
                    when (name) {
                        "home_action_bar_searchbtn" -> 101
                        "package_search_et_content" -> 102
                        else -> 0
                    }
            }
            val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            setContentView(root)
            val home = Button(this).apply { id = 101; text = "搜索" }
            input = EditText(this).apply { id = 102; setSingleLine(true); setText(initial) }
            result = TextView(this)
            val add = Button(this).apply { text = "添加包裹"; setOnClickListener { adds++ } }
            home.setOnClickListener {
                searches++
                root.removeView(home)
                root.addView(input)
            }
            input.setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEARCH) {
                    submitted = input.text.toString()
                    result.text = "快递单号：" + submitted
                    root.addView(result)
                    root.addView(add)
                }
                true
            }
            root.addView(home)
        }
    }

    private val tn = "TEST12345678901"
    private val events = mutableListOf<Int>()
    private var returnedCode = ""
    private val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
        override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
            events.add(resultCode)
            if (resultCode == Wire.CODE) returnedCode = resultData?.getString("code").orEmpty()
        }
    }

    private val job = java.util.UUID.randomUUID().toString()
    private fun command(stage: Int, id: String = job) {
        val intent = Intent(Wire.ACTION).setPackage(Apps.PKG_CAINIAO)
            .putExtra("id", id).putExtra("until", SystemClock.elapsedRealtime() + 9000L)
            .putExtra("tracking", tn).putExtra("stage", stage).putExtra("reply", receiver)
        // Exercise only the module's own command handler. The real probe tests transport separately.
        val method = CainiaoImportUi::class.java.getDeclaredMethod("command", Intent::class.java)
        method.isAccessible = true
        method.invoke(CainiaoImportUi, intent)
    }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    private fun fixture(initial: String = "", check: (Screen) -> Unit) {
        val ctrl = Robolectric.buildActivity(Screen::class.java).setup()
        val activity = ctrl.get()
        activity.show(initial)
        idle(120)
        CainiaoImportUi.onActivityResumed(activity)
        try {
            command(Wire.PROBE)
            idle(10)
            assertEquals(listOf(Wire.CONNECTED), events)
            assertEquals(0, activity.searches)
            command(Wire.BEGIN)
            idle(1300)
            check(activity)
        } finally {
            command(Wire.CANCEL)
            CainiaoImportUi.onActivityPaused(activity)
            ctrl.pause().stop().destroy()
        }
    }

    @Test fun exactlyOneClickAfterMatchingApproval() = fixture { activity ->
        assertEquals(1, activity.searches)
        assertEquals(tn, activity.submitted)
        assertEquals(0, activity.adds)
        assertEquals(Wire.CHECK, events.last())
        command(Wire.APPROVE, "unrelated")
        idle(450)
        assertEquals(0, activity.adds)
        command(Wire.APPROVE)
        idle(5_100)
        assertEquals(Wire.SUBMITTED, events.last())
        command(Wire.APPROVE)
        command(Wire.BEGIN)
        idle(1300)
        assertEquals(1, activity.adds)
        assertEquals(1, activity.searches)
    }

    @Test fun visibleCodeBeforeApprovalSkipsAdding() = fixture { activity ->
        activity.showCode("05-2288")
        idle(650)
        command(Wire.APPROVE)
        idle(500)
        assertEquals(Wire.CODE, events.last())
        assertEquals("05-2288", returnedCode)
        assertEquals(0, activity.adds)
    }

    @Test fun oneCodeAfterAddingIsDeliveredOnceWithoutFurtherClicks() = fixture { activity ->
        command(Wire.APPROVE)
        idle(650)
        assertEquals(1, activity.adds)
        activity.showCode("05-4481")
        idle(5_600)
        assertEquals(Wire.CODE, events.last())
        assertEquals(1, events.count { it == Wire.CODE })
        assertEquals("05-4481", returnedCode)
        assertEquals(1, activity.adds)
    }

    @Test fun changedResultBetweenCheckAndApprovalIsNeverAdded() = fixture { activity ->
        assertEquals(Wire.CHECK, events.last())
        activity.result.text = "快递单号：OTHER12345678901"
        command(Wire.APPROVE)
        idle(600)
        assertEquals(Wire.STOPPED, events.last())
        assertEquals(0, activity.adds)
    }

    @Test fun leavesCurrentSearchTextUntouched() = fixture("保留输入") { activity ->
        assertEquals("保留输入", activity.input.text.toString())
        assertEquals("", activity.submitted)
        assertEquals(Wire.STOPPED, events.last())
        assertEquals(0, activity.adds)
    }

    @Test fun cancellingBeforeApprovalDoesNotSubmit() = fixture { activity ->
        assertEquals(Wire.CHECK, events.last())
        command(Wire.CANCEL)
        command(Wire.APPROVE)
        idle(600)
        assertEquals(Wire.STOPPED, events.last())
        assertEquals(0, activity.adds)
    }
}
