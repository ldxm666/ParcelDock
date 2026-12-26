package com.crola.pickup

import android.app.Application
import android.app.Instrumentation
import android.os.Build
import android.util.Log
import com.crola.pickup.core.StoreClient
import com.crola.pickup.hook.CainiaoHooks
import com.crola.pickup.hook.PddHooks
import com.crola.pickup.model.Apps
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * libxposed API 102 entry. Instantiated by LSPosed once per process for each package in
 * META-INF/xposed/scope.list (com.xunmeng.pinduoduo, com.cainiao.wireless).
 */
class PickupModule : XposedModule() {

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        StoreClient.logger = { msg -> log(Log.INFO, TAG, msg) }
        StoreClient.attachModule(this)
        log(Log.INFO, TAG, "module loaded process=${param.processName} api=${getApiVersion()} fw=${getFrameworkName()}/${getFrameworkVersion()}")
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        val app = Apps.ofPackage(param.packageName)
        if (app == null) {
            detach()
            return
        }
        val cl: ClassLoader = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) param.defaultClassLoader
            else Thread.currentThread().contextClassLoader
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "defaultClassLoader unavailable: $t")
            Thread.currentThread().contextClassLoader ?: return
        }
        try {
            installContextHook(cl)
            when (app) {
                Apps.PDD -> PddHooks.install(this, cl)
                Apps.CAINIAO -> {
                    StoreClient.addAppReadyListener { context -> com.crola.pickup.core.CainiaoImportUi.attach(context) }
                    CainiaoHooks.install(this, cl)
                }
            }
            log(Log.INFO, TAG, "hooks installed for ${param.packageName}")
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "install failed for ${param.packageName}: ${t}", t)
        }
    }

    /** Capture the host Application as soon as it is created so we can call the store provider. */
    private fun installContextHook(cl: ClassLoader) {
        try {
            val inst = classOrNull("android.app.Instrumentation", cl) ?: return
            val m = inst.getDeclaredMethod("callApplicationOnCreate", Application::class.java)
            hook(m).intercept { chain ->
                val app = chain.getArg(0) as? Application
                if (app != null) StoreClient.onApplication(app)
                chain.proceed()
            }
            log(Log.INFO, TAG, "context hook installed")
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "context hook failed: $t")
        }
    }

    private fun classOrNull(name: String, cl: ClassLoader): Class<*>? = try {
        Class.forName(name, false, cl)
    } catch (_: Throwable) {
        try {
            Class.forName(name)
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        const val TAG = "PickupCode"
    }
}
