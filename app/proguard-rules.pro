# GTSTORE Admin R8 / ProGuard Rules

# Preserve entry points and WorkManager workers
-keep public class com.gtstore.agent.FormiguinhaCatalogUpdateWorker { *; }
-keep public class com.gtstore.agent.FormiguinhaForegroundService { *; }
-keep public class com.gtstore.GTStoreApplication { *; }
-keep public class com.gtstore.MainActivity { *; }
-keep class com.gtstore.BuildConfig { *; }

# Preserve annotations, generics & WebView JavascriptInterface methods
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep Tink / EncryptedSharedPreferences cryptographic primitives
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**
-dontwarn javax.annotation.**
-dontwarn com.google.errorprone.annotations.**

# NanoHTTPD & Jsoup
-keep class fi.iki.elonen.** { *; }
-dontwarn fi.iki.elonen.**
-keep class org.jsoup.** { *; }
-dontwarn org.jsoup.**

# OkHttp & Okio (TLS / CertificatePinner)
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
