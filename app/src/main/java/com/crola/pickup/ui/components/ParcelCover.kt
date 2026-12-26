package com.crola.pickup.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextGeometricTransform
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.crola.pickup.model.Parcel
import com.crola.pickup.model.Purchase
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.theme.PickupIcons
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/** Independent HTTP client with no platform session, referrer or cookies. Never follow redirects. */
internal object CoverImages {
    private const val MAX_DOWNLOAD = 3L * 1024 * 1024
    private val cache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }
    private val images by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(8, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
    }

    private fun decode(source: ImageDecoder.Source, limit: Int) = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val w = info.size.width
        val h = info.size.height
        require(w > 0 && h > 0 && w.toLong() * h <= 100_000_000L)
        val longest = maxOf(w, h)
        if (longest > limit) decoder.setTargetSize(maxOf(1, w * limit / longest), maxOf(1, h * limit / longest))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }

    /** Copy only pixels so the result survives picker grant expiry and contains no file metadata. */
    fun import(context: Context, uri: Uri): ByteArray {
        require(uri.scheme == "content")
        val bitmap = decode(ImageDecoder.createSource(context.contentResolver, uri), 448)
        return ByteArrayOutputStream().use { stream ->
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, stream))
            stream.toByteArray().also { require(it.size in 1..262144) }
        }
    }

    private fun remote(url: String): ByteArray? {
        if (Purchase.safeImage(url).isEmpty()) return null
        val request = Request.Builder().url(url).header("Accept", "image/*").build()
        return images.newCall(request).execute().use { response ->
            val body = response.body ?: return null
            if (!response.isSuccessful || body.contentLength() > MAX_DOWNLOAD || body.contentType()?.type != "image") return null
            val source = body.source()
            if (source.request(MAX_DOWNLOAD + 1)) return null
            source.readByteArray()
        }
    }

    suspend fun load(context: Context, local: String, url: String, draft: ByteArray?): Bitmap? =
        withContext(Dispatchers.IO) {
            try {
                val key = if (local.isNotEmpty()) "local:$local" else url
                if (draft == null) cache.get(key)?.let { return@withContext it }
                val bytes = draft ?: if (local.isNotEmpty()) PickupDb.get(context).readCover(local) else remote(url)
                if (bytes == null) return@withContext null
                val image = decode(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), 320)
                if (draft == null) cache.put(key, image)
                image
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
}

@Composable
fun ParcelCover(parcel: Parcel, modifier: Modifier, draft: ByteArray? = null) {
    val c = Tokens.colors
    val context = LocalContext.current.applicationContext
    val platform = parcel.purchase.label(parcel.app)
    val shades = when (platform) {
        "淘宝" -> listOf(Color(0xFFB93804), Color(0xFFD55800))
        "天猫" -> listOf(Color(0xFF610B27), Color(0xFFCD1641))
        "闲鱼" -> listOf(Color(0xFF8C5400), Color(0xFFAE6300))
        "京东" -> listOf(Color(0xFFA60619), Color(0xFFE32222))
        "拼多多" -> listOf(Color(0xFFBE1022), Color(0xFFE33413))
        "抖音" -> listOf(Color(0xFF151525), Color(0xFF005C68))
        "菜鸟" -> listOf(Color(0xFF134CAB), Color(0xFF166AD1))
        else -> listOf(Color(0xFF20483F), Color(0xFF306957))
    }
    Box(modifier.clip(RoundedCornerShape(13.dp)).background(c.surfaceAlt)) {
        key(parcel.coverId, parcel.purchase.cover, draft) {
            val bitmap by produceState<Bitmap?>(null) {
                value = CoverImages.load(context, parcel.coverId, parcel.purchase.cover, draft)
            }
            val image = bitmap
            if (image != null) {
                Image(image.asImageBitmap(), "商品封面", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Icon(PickupIcons.Parcel, null, tint = c.inkFaint,
                    modifier = Modifier.align(Alignment.Center).padding(top = 10.dp).size(30.dp))
            }
        }
        Text(
            platform, color = Color.White, maxLines = 1,
            style = Type.caption.copy(fontWeight = FontWeight.Black, letterSpacing = 0.6.sp,
                textGeometricTransform = TextGeometricTransform(skewX = -0.12f)),
            modifier = Modifier.align(Alignment.TopStart)
                .background(Brush.horizontalGradient(shades), RoundedCornerShape(bottomEnd = 9.dp))
                .padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}
