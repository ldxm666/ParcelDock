# LSPosed / libxposed API 102 entry point (instantiated reflectively from META-INF/xposed/java_init.list)
-keep class com.crola.pickup.PickupModule { *; }
-keep class com.crola.pickup.hook.** { *; }
-keep class com.crola.pickup.core.** { *; }
-keep class com.crola.pickup.model.** { *; }
-keep class com.crola.pickup.store.** { *; }
-dontwarn io.github.libxposed.**

# PDD native signer JNI stubs (FindClass / RegisterNatives by exact package+class+method name)
-keep class com.xunmeng.pinduoduo.secure.** { *; }

# Keep activities/services/providers/receivers referenced by AndroidManifest or reflection
-keep class com.crola.pickup.standalone.** { *; }
-keep class com.crola.pickup.service.** { *; }
-keep class com.crola.pickup.live.** { *; }
-keep class com.crola.pickup.capture.** { *; }

# Keep Kotlin metadata / coroutines / Compose / ML Kit essentials
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn kotlinx.coroutines.**
-dontwarn dev.chrisbanes.haze.**
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**
-dontwarn com.google.android.datatransport.**
