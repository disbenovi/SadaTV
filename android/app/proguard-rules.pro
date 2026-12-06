-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# JNA & UniFFI
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.Library { *; }
-keep class * implements com.sun.jna.Structure { *; }
-keep class * implements com.sun.jna.Structure$ByValue { *; }
-keep class * implements com.sun.jna.Structure$ByReference { *; }
-keep class * implements com.sun.jna.Callback { *; }
-keepclassmembers class * extends com.sun.jna.Structure { <fields>; }
-keep class uniffi.tivi_core.** { *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**

# Jellyfin Media3 FFmpeg & Media3
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keepclassmembers class androidx.media3.decoder.ffmpeg.** { *; }
-dontwarn androidx.media3.**

# Type-safe Navigation + Kotlinx Serialization routes
-keep,includedescriptorclasses class app.navi.sadatv.navigation.TiviRoute** { *; }
-keepclassmembers class app.navi.sadatv.navigation.TiviRoute** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
