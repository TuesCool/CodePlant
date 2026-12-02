-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions

# Keep WebView @JavascriptInterface bridge methods intact under R8
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.codeplant.portal.MainActivity$** { *; }

# Keep Shizuku AIDL / UserService & Android runtime components
-keep class com.codeplant.portal.shell.** { *; }
-keep class rikka.shizuku.** { *; }
-keep class com.codeplant.portal.accessibility.** { *; }
-keep class com.codeplant.portal.notification.** { *; }
-keep class com.codeplant.portal.service.** { *; }
-keep class com.codeplant.portal.qq.** { *; }
-keep class com.codeplant.portal.engine.** { *; }

# Suppress optional JVM runtime warnings from OkHttp / Coroutines
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
-dontwarn kotlinx.coroutines.**
