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
-keep class com.codeplant.portal.toolbox.** { *; }
-keep class com.tom_roush.pdfbox.** { *; }

# Suppress optional JVM runtime warnings from OkHttp / Coroutines / PDFBox / MLKit
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
-dontwarn kotlinx.coroutines.**
-dontwarn com.tom_roush.pdfbox.**
-dontwarn com.tom_roush.fontbox.**
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**
-dontwarn java.awt.**
-dontwarn javax.imageio.**
