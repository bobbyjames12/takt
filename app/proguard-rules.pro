# Keep Kotlin serialization & Room entities
-keepattributes *Annotation*, InnerClasses
-dontwarn kotlinx.serialization.**
-keep,includedescriptorclasses class dev.takt.app.ai.**$$serializer { *; }
-keepclassmembers class dev.takt.app.ai.** {
    *** Companion;
}
-keepclasseswithmembers class dev.takt.app.ai.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-dontwarn org.bouncycastle.**
