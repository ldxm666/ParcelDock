package com.crola.pickup

import android.graphics.BitmapFactory
import android.net.Uri
import com.crola.pickup.ui.components.CoverImages
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V105CoverTest {
    @Test fun pickedImageIsCopiedAndDownsampledAsJpeg() {
        val app = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://test.fixtures/cover")
        val resolver = shadowOf(app.contentResolver)
        resolver.registerInputStreamSupplier(uri) { app.resources.openRawResource(R.drawable.ic_author_avatar) }
        val bytes = CoverImages.import(app, uri)
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertTrue(bytes.size in 1..262144)
        assertTrue(bytes[0].toInt() and 255 == 255 && bytes[1].toInt() and 255 == 216)
        assertTrue(maxOf(decoded.width, decoded.height) <= 448)
    }
}
