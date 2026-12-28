# Strawberry Voice Assistant — R8 / ProGuard keep rules for 0-warning Play builds

# Preserve line numbers and source file info for Play Console crash symbolication
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *; }
-keep,includedescriptorclasses class com.lorem.strawberry.**$$serializer { *; }
-keepclassmembers class com.lorem.strawberry.** {
    *** Companion;
}
-keepclasseswithmembers class com.lorem.strawberry.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class com.lorem.strawberry.** { *; }

# Ktor + OkHttp + SLF4J optional bridges
-keep class io.ktor.** { *; }
-keepclassmembers class io.ktor.** { *; }
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-dontwarn io.ktor.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.slf4j.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Kotlin Metadata
-keep class kotlin.Metadata { *; }

# Tink & AndroidX Security Crypto (EncryptedSharedPreferences)
-keep class com.google.crypto.tink.** { *; }
-keep class androidx.security.crypto.** { *; }
-dontwarn com.google.crypto.tink.**
-dontwarn com.google.errorprone.annotations.**

# Room entities & DAOs
-keep class com.lorem.strawberry.chat.** { *; }
-keep class com.lorem.strawberry.notes.** { *; }

# Google Play Billing, Play Review, Play Install Referrer, Google Sign-In & SafeParcelable
-keep class com.android.billingclient.api.** { *; }
-keep class com.android.installreferrer.** { *; }
-keep class com.google.android.play.core.** { *; }
-keep class com.google.android.gms.auth.api.signin.** { *; }
-keep class com.google.android.gms.common.api.** { *; }
-keep class * implements com.google.android.gms.common.internal.safeparcel.SafeParcelable {
    public static final *** NULL;
}
-keepnames class * extends android.os.Parcelable
-keepclassmembers class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}
-keepclassmembers class * extends com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable {
    public static final android.os.Parcelable$Creator *;
}
-dontwarn com.google.android.play.core.**
-dontwarn com.google.android.gms.**

# Keep Android service/receiver/provider entry points referenced in AndroidManifest.xml
-keep class com.lorem.strawberry.assistant.** { *; }
-keep class com.lorem.strawberry.widget.** { *; }
-keep class com.lorem.strawberry.audio.CarBluetoothReceiver { *; }
-keep class com.lorem.strawberry.conversation.ConversationService { *; }
