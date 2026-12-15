# GTSTORE Admin R8 / ProGuard Rules

# Preserve entry points and WorkManager workers
-keep public class com.gtstore.CatalogLinkAuditWorker { *; }
-keep public class com.gtstore.agent.FormiguinhaForegroundService { *; }
-keep public class com.gtstore.GTStoreApplication { *; }
-keep public class com.gtstore.MainActivity { *; }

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

# Firebase Realtime Database (used for PS4 order queue when google-services.json is provided)
-keepattributes Signature
-keepattributes *Annotation*
-keepclassmembers class com.gtstore.Order { *; }
-keepclassmembers enum com.gtstore.OrderStatus { *; }
-dontwarn com.google.firebase.**
-dontwarn com.google.android.gms.**

# OkHttp & Okio (TLS / CertificatePinner)
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
