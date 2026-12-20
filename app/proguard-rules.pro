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
-dontwarn io.ktor.**
-dontwarn org.slf4j.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Room entities & DAOs
-keep class com.lorem.strawberry.chat.** { *; }

# Google Play Billing, Play Review & Google Sign-In
-keep class com.android.billingclient.api.** { *; }
-keep class com.google.android.play.core.** { *; }
-dontwarn com.google.android.play.core.**

# Keep Android service/receiver/provider entry points referenced in AndroidManifest.xml
-keep class com.lorem.strawberry.assistant.** { *; }
-keep class com.lorem.strawberry.widget.** { *; }
-keep class com.lorem.strawberry.conversation.ConversationService { *; }
