# Keep kotlinx.serialization serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.cellcon.app.**$$serializer { *; }
-keepclassmembers class com.cellcon.app.** {
    *** Companion;
}
-keepclasseswithmembers class com.cellcon.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}
