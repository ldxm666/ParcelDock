package com.crola.pickup.ui.barcode

import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.crola.pickup.model.Apps

/** Let Cainiao present its own live code. Never pass a code or an account in the intent. */
internal fun openCainiaoStation(context: Context, forCapture: Boolean = false): Boolean {
    // The identity page itself is private. Use the same entry point as the launcher.
    val opened = runCatching {
        val home = context.packageManager.getLaunchIntentForPackage(Apps.PKG_CAINIAO)
            ?: return@runCatching false
        context.startActivity(home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
    val message = when {
        !opened -> "无法打开菜鸟，请检查是否已安装或更新"
        forCapture -> "点菜鸟首页「出库码」，显示完整条码后点悬浮球"
        else -> "请点菜鸟首页右上角的「出库码」"
    }
    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    return opened
}
