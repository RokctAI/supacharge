# Keep device_info plugin classes
-keep class io.flutter.plugins.deviceinfo.** { *; }

# Keep plugin classes in general
-keep class io.flutter.plugins.** { *; }
-keep class io.flutter.plugin.**  { *; }

# Additional common rules for Flutter apps
-keep class androidx.lifecycle.** { *; }
-keep class androidx.core.** { *; }
-keep class androidx.fragment.** { *; }

# Optional HMS/EMUI and BouncyCastle paths referenced by Huawei SDKs but not
# bundled; guarded at runtime, so suppress R8's missing-class errors.
-dontwarn com.huawei.android.os.**
-dontwarn com.huawei.hianalytics.**
-dontwarn com.huawei.libcore.io.**
-dontwarn org.bouncycastle.**

# Optional platform bridges, resolved by name in MainActivity's
# registerOptionalBridges. R8 sees no reference to them at all, so without a
# keep they are shrunk out of the release build and the lookup throws
# ClassNotFoundException - which the caller correctly reads as "this app was
# composed without that SDK" and silently does nothing, in release only.
# The class name must also survive obfuscation (no allowobfuscation), and
# `public *` covers both callable shapes: the INSTANCE singleton of a Kotlin
# `object` and a @JvmStatic register.
-keep,allowoptimization class **.DefaultHomeBridge { public *; }
-keep,allowoptimization class **.AppChangesBridge { public *; }
-keep,allowoptimization class **.LauncherVerseWidgetBridge { public *; }
-keep,allowoptimization class **.SticksCallBridge { public *; }
-keep,allowoptimization class **.SticksNotifyBridge { public *; }
-keep,allowoptimization class **.LauncherPhoneBridge { public *; }
-keep,allowoptimization class **.SticksLauncherBridge { public *; }
-keep,allowoptimization class **.LauncherStickBridge { public *; }
-keep,allowoptimization class **.NotifyLook { public *; }
-keep,allowoptimization class **.OnePressBridge { public *; }
