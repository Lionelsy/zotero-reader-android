# ProGuard rules for Zotero Reader

# Keep kotlinx.serialization generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class io.github.lionelsy.zoteroreader.**$$serializer { *; }
-keepclassmembers class io.github.lionelsy.zoteroreader.** {
    *** Companion;
}
-keepclasseswithmembers class io.github.lionelsy.zoteroreader.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep Retrofit service interfaces and coroutines
-keepattributes Signature, Exceptions
-keep,allowobfuscation,allowshrinking interface retrofit2.Call
-keep,allowobfuscation,allowshrinking class retrofit2.Response
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation

# Keep Room database & entities
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-dontwarn androidx.room.paging.**

# Tink 1.8.0 references Error Prone annotations that are compile-time only.
-dontwarn com.google.errorprone.annotations.**

# SecretFailureClassifier matches these exception names at runtime, and crash
# breadcrumbs record the exception class name.
-keep class io.github.lionelsy.zoteroreader.data.prefs.SecretContainerCorruptedException
-keep class com.google.crypto.tink.shaded.protobuf.InvalidProtocolBufferException
