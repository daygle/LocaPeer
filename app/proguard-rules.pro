# @Serializable classes need no rules here: kotlinx.serialization ships its own.

# secp256k1
-keep class fr.acinq.secp256k1.** { *; }

# Bouncy Castle: the app calls the cipher and hash classes directly, never by name, so
# R8 can drop the rest of the library.
-dontwarn org.bouncycastle.**

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**

# MapLibre ships its own consumer rules; keep the JNI-facing classes in full.
-keep class org.maplibre.android.** { *; }
-dontwarn org.maplibre.android.**

# ZXing
-keep class com.google.zxing.** { *; }
