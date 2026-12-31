# Keep class/method names readable for transparent security audits & Play Protect review
-dontobfuscate

# Keep kotlinx.serialization serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.uconnection.cellcon.**$$serializer { *; }
-keepclassmembers class com.uconnection.cellcon.** {
    *** Companion;
}
-keepclasseswithmembers class com.uconnection.cellcon.** {
    kotlinx.serialization.KSerializer serializer(...);
}
