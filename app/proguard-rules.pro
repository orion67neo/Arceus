# Keep kotlinx.serialization classes
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class com.autoflowbot.model.**$$serializer { *; }
-keepclassmembers class com.autoflowbot.model.** {
    *** Companion;
}
-keepclasseswithmembers class com.autoflowbot.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
