# Readable crash reports from minified builds (CrashReporter).
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# kotlinx.serialization — keep @Serializable metadata and generated serializers.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class **$$serializer { *; }
-keepclasseswithmembers class com.anirin.data.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.anirin.data.model.**$$serializer { *; }
-keep class com.anirin.data.model.** { *; }

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**

# secp256k1, used by TV pairing's key agreement.
#
# Only the `Secp256k1` facade is referenced from Kotlin; it reaches its JNI backend reflectively,
# so R8 can otherwise see the implementation as unreachable and shrink it away.
-keep class fr.acinq.secp256k1.** { *; }
-keep class com.anirin.data.announce.AnnouncementWorker { *; }
-keep class com.anirin.data.usage.UsagePingWorker { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
# libengine.so binds these JNI symbols by their exact JVM names.
-keep class webtor.app.EngineHost {
    native <methods>;
}
-dontwarn fr.acinq.secp256k1.**
