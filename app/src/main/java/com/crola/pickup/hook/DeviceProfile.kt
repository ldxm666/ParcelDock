package com.crola.pickup.hook

import android.graphics.Point
import android.os.Build
import android.util.DisplayMetrics
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * 平板设备画像（Pixel Tablet / tangorpro）。
 *
 * 为什么是这台：
 *  - UA 里的机型名与 Build.MODEL 同名（"Pixel Tablet"），Chrome 的 Client Hints 也能对上；
 *  - 2560x1600 @ 320dpi(2.0x) = 800x1280dp，smallestScreenWidthDp = 800 > Android 平板分界线 600dp。
 *
 * 自洽规则（改这里之前先读）：
 *  1. 只改「硬件类」字段：MANUFACTURER / BRAND / MODEL / DEVICE / PRODUCT / BOARD / HARDWARE /
 *     BOOTLOADER / RADIO / SERIAL / ID / DISPLAY / FINGERPRINT。
 *  2. 不动 OS 版本字段（Build.VERSION.RELEASE / SDK_INT）：SDK_INT 是编译期常量，会被 kotlinc 内联进
 *     调用方字节码，改了不生效；硬把 RELEASE 改成 "14" 只会造出「RELEASE=14 而 SDK_INT=35」的矛盾。
 *     所以 Android 版本一律沿用真机（[androidRelease]），H5 层的 UA 也读同一个值，两层永远一致。
 *  3. 不动设备唯一标识（ANDROID_ID / IMEI / Build.SERIAL 的读取入口）：PDD 的 device_id 是
 *     MD5(gc2.c.D(ctx, "com.xunmeng.pinduoduo.login.mvp.LoginPresenter"))，一旦改了 ANDROID_ID，
 *     device_id 就变了 = 变成一台「新设备」，登录风控（54011）比顶号更麻烦。
 *     本画像只换「设备类别」，不换「设备身份」。
 *  4. FINGERPRINT 用真机的 RELEASE / ID / INCREMENTAL / TYPE / TAGS 现场拼，保证
 *     Build.FINGERPRINT 与 Build.ID / Build.VERSION.RELEASE 逐段对得上，不会出现前后矛盾。
 *
 * 本文件不依赖 libxposed，可被 UI 侧（PddStandalone 的 UA / Client Hints）直接引用。
 */
object DeviceProfile {

    /**
     * 总开关：默认关闭。实测拼多多多设备限制由服务端会话策略决定，改写 Build / Display
     * 无法阻止 H5 顶号，反而会在原生 PDD App 进程内造成 Java 层与 native (`ro.product.model`)
     * 指纹不一致。当前改为 Hook 优先架构，保持真机原生指纹不被篡改。
     */
    const val SPOOF_ENABLED = false

    // —— 硬件身份（Pixel Tablet, 2023, 代号 tangorpro）——
    const val MANUFACTURER = "Google"
    const val BRAND = "google"
    const val MODEL = "Pixel Tablet"
    const val DEVICE = "tangorpro"
    const val PRODUCT = "tangorpro"
    const val BOARD = "tangorpro"
    const val HARDWARE = "tangorpro"
    const val BOOTLOADER = "unknown"
    const val RADIO = "unknown"
    const val SERIAL = "unknown"

    // —— 屏幕：2560x1600 物理像素，320dpi(=2.0x)，10.95" 面板 ≈ 276ppi ——
    const val SCREEN_LONG_EDGE_PX = 2560
    const val SCREEN_SHORT_EDGE_PX = 1600
    const val DENSITY_DPI = 320
    const val DENSITY = 2.0f
    const val XDPI = 276f
    const val YDPI = 276f

    /** 1280x800dp；最小宽度 800dp（> 600dp 平板分界线）。 */
    const val SCREEN_WIDTH_DP = 1280
    const val SCREEN_HEIGHT_DP = 800
    const val SMALLEST_SCREEN_WIDTH_DP = 800

    /** 真机 Android 版本（"14" / "15" …）。OS 版本不伪装，两层都用它。 */
    fun androidRelease(): String =
        Build.VERSION.RELEASE?.takeIf { it.isNotBlank() } ?: "14"

    /** Pixel 风格 build id；真机 release 没有对应项时返回 null（调用方沿用真机 Build.ID）。 */
    fun pixelBuildId(release: String): String? = when (release) {
        "13" -> "TQ3A.230805.001"
        "14" -> "UQ1A.240205.002"
        "15" -> "AP4A.250105.002"
        "16" -> "BP2A.250605.004"
        else -> null
    }

    /** 要写进 android.os.Build 的静态字段表（含 FINGERPRINT 的现场推导）。 */
    fun buildFields(): Map<String, String> {
        val release = androidRelease()
        val id = pixelBuildId(release) ?: Build.ID.orEmpty()
        val fingerprint = buildString {
            append(BRAND).append('/').append(PRODUCT).append('/').append(DEVICE).append(':')
            append(release).append('/').append(id).append('/').append(Build.VERSION.INCREMENTAL).append(':')
            append(Build.TYPE).append('/').append(Build.TAGS)
        }
        val map = LinkedHashMap<String, String>()
        map["MANUFACTURER"] = MANUFACTURER
        map["BRAND"] = BRAND
        map["MODEL"] = MODEL
        map["DEVICE"] = DEVICE
        map["PRODUCT"] = PRODUCT
        map["BOARD"] = BOARD
        map["HARDWARE"] = HARDWARE
        map["BOOTLOADER"] = BOOTLOADER
        map["RADIO"] = RADIO
        map["SERIAL"] = SERIAL
        if (id.isNotEmpty()) {
            map["ID"] = id
            map["DISPLAY"] = id
        }
        if (fingerprint.isNotBlank()) map["FINGERPRINT"] = fingerprint
        return map
    }

    /**
     * 反射改写 android.os.Build 的静态字段（static final 无法 hook，只能改值）。
     * 必须在 PDD 任何业务类读这些字段之前调用（PddHooks.install → onPackageLoaded，早于 Application.onCreate）。
     * 返回成功改写的字段名。
     */
    /** Last failure reason per field (diagnostics only; never contains secrets). */
    @Volatile var lastError: String = ""
        private set

    fun applyBuildFields(): List<String> {
        val done = ArrayList<String>()
        val errs = StringBuilder()
        val cls = try {
            Class.forName("android.os.Build")
        } catch (_: Throwable) {
            return done
        }
        for ((name, value) in buildFields()) {
            if (value.isEmpty()) continue
            try {
                val f = cls.getDeclaredField(name)
                if (f.get(null) == value) {
                    done.add(name)
                    continue
                }
                if (writeStaticString(f, value)) {
                    done.add(name)
                } else {
                    errs.append(name).append("=write-failed;")
                }
            } catch (t: Throwable) {
                errs.append(name).append('=').append(t.javaClass.simpleName).append(';')
            }
        }
        lastError = errs.toString()
        return done
    }

    /** 先试 sun.misc.Unsafe（绕开 static final 写保护），再回退到清 FINAL 修饰符 + Field.set。 */
    /** Diagnostics: why the last static-field write failed (never contains secrets). */
    @Volatile var lastWriteError: String = ""
        private set

    private fun writeStaticString(f: Field, value: String): Boolean {
        val why = StringBuilder()
        try {
            val unsafeCls = Class.forName("sun.misc.Unsafe")
            val theUnsafe = unsafeCls.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            val base = unsafeCls.getMethod("staticFieldBase", Field::class.java).invoke(theUnsafe, f)
            val offset = unsafeCls.getMethod("staticFieldOffset", Field::class.java).invoke(theUnsafe, f) as Long
            unsafeCls.getMethod("putObject", Any::class.java, java.lang.Long.TYPE, Any::class.java)
                .invoke(theUnsafe, base, offset, value)
            if (f.get(null) == value) return true
        } catch (t: Throwable) {
            why.append("unsafe:").append(t.javaClass.simpleName).append(':').append(t.message?.take(60)).append('|')
        }
        val ok = try {
            f.isAccessible = true
            f.set(null, value)
            if (f.get(null) == value) return true
            why.append("fieldset:value-mismatch|")
            // Older ART only: strip the FINAL modifier, then retry.
            val mods = Field::class.java.getDeclaredField("modifiers").apply { isAccessible = true }
            mods.setInt(f, f.modifiers and Modifier.FINAL.inv())
            f.set(null, value)
            f.get(null) == value
        } catch (t: Throwable) {
            why.append("fieldset:").append(t.javaClass.simpleName).append(':').append(t.message?.take(60))
            false
        }
        if (!ok) lastWriteError = why.toString()
        return ok
    }

    /** 把 Point 填成平板尺寸。rotation 取 Display.getRotation()：0/2 竖屏，1/3 横屏。 */
    fun fillSize(p: Point, rotation: Int) {
        val landscape = rotation == 1 || rotation == 3
        p.x = if (landscape) SCREEN_LONG_EDGE_PX else SCREEN_SHORT_EDGE_PX
        p.y = if (landscape) SCREEN_SHORT_EDGE_PX else SCREEN_LONG_EDGE_PX
    }

    /**
     * 把 DisplayMetrics 填成平板屏幕参数。
     * 只改调用方传进来的 out 参数副本，不动 Resources.getDisplayMetrics() 的实时 metrics ——
     * 改那个会把 PDD 的界面按 2560px 排版，在 1080px 的真机上直接撑爆。
     */
    fun fillMetrics(dm: DisplayMetrics, rotation: Int) {
        val landscape = rotation == 1 || rotation == 3
        dm.widthPixels = if (landscape) SCREEN_LONG_EDGE_PX else SCREEN_SHORT_EDGE_PX
        dm.heightPixels = if (landscape) SCREEN_SHORT_EDGE_PX else SCREEN_LONG_EDGE_PX
        dm.density = DENSITY
        @Suppress("DEPRECATION")
        dm.scaledDensity = DENSITY
        dm.densityDpi = DENSITY_DPI
        dm.xdpi = XDPI
        dm.ydpi = YDPI
    }
}
