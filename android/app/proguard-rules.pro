# ---------------------------------------------------------------------------
# Keep line numbers in release stack traces (uploaded via Play Console).
# ---------------------------------------------------------------------------
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Preserve generic signatures and annotations (required by Gson TypeToken,
# Retrofit, and @SerializedName).
-keepattributes Signature,*Annotation*,EnclosingMethod,InnerClasses

# ---------------------------------------------------------------------------
# Gson — reflection-based (de)serialization of every model below relies on
# field names surviving minification. Without these rules R8 renames every
# field to a/b/c and relay events deserialize into all-default objects,
# producing an empty feed in release builds.
# ---------------------------------------------------------------------------
-keep class com.google.gson.** { *; }
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
# Gson uses sun.misc.Unsafe on older Androids; keep its constructors.
-keepclassmembers,allowobfuscation,allowshrinking class * {
    <init>(...);
}

# All app data classes consumed/produced by Gson (Nostr, Cashu, domain models).
-keep class net.minipod.android.core.nostr.** { *; }
-keep class net.minipod.android.core.cashu.** { *; }
-keep class net.minipod.android.domain.models.** { *; }
-keepclassmembers class net.minipod.android.** {
    <fields>;
}

# Kotlin metadata + companion objects (needed for reflective access to
# Kotlin data classes via Gson).
-keep class kotlin.Metadata { *; }
-keepclassmembers class **$Companion { *; }
-keepclasseswithmembers class * { kotlin.Metadata *; }

# ---------------------------------------------------------------------------
# OkHttp / Okio (websockets used by relays). These ship consumer rules but
# we add the canonical safety net.
# ---------------------------------------------------------------------------
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-keep class okio.** { *; }

# ---------------------------------------------------------------------------
# Crypto — secp256k1 JNI bindings and BouncyCastle reflection. R8 strips
# unused providers / native method holders → signing & NIP-44/04 decryption
# silently fail in release.
# ---------------------------------------------------------------------------
-keep class fr.acinq.secp256k1.** { *; }
-keep class org.bitcoin.** { *; }
-keep class org.bouncycastle.** { *; }
-keep interface org.bouncycastle.** { *; }
-keep class * extends java.security.Provider { *; }
-keepclassmembers class * {
    native <methods>;
}

# ---------------------------------------------------------------------------
# Media3 / ExoPlayer — has its own consumer rules; this is a safety net for
# decoder/renderer reflection paths.
# ---------------------------------------------------------------------------
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# ---------------------------------------------------------------------------
# Koin DI — uses reflection to instantiate ViewModels by class reference.
# Losing constructor signatures here crashes module loading on startup.
# ---------------------------------------------------------------------------
-keep class net.minipod.android.presentation.**.*ViewModel { *; }
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    public <init>(...);
}

# ---------------------------------------------------------------------------
# Coil — image loader, uses kotlinx-coroutines + reflection internally.
# ---------------------------------------------------------------------------
-dontwarn coil.**
-keep class coil.** { *; }

# ---------------------------------------------------------------------------
# Timber & misc.
# ---------------------------------------------------------------------------
-dontwarn timber.log.**

# ---------------------------------------------------------------------------
# MarmotKit (UniFFI bindings over JNA): the native library finds these classes,
# fields and callbacks by name, so none of them may be renamed or removed.
# ---------------------------------------------------------------------------
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class dev.ipf.marmotkit.** { *; }
-keep class io.crates.keyring.** { *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**
