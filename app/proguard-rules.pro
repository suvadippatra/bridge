# Bridge R8 / ProGuard Configuration

# Preserve kotlinx.serialization generated serializers and sealed packet hierarchy
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.omni.bridge.**$$serializer { *; }
-keepclassmembers class com.omni.bridge.** {
    *** Companion;
}
-keepclasseswithmembers class com.omni.bridge.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers enum com.omni.bridge.** {
    *;
}
-keep class com.omni.bridge.ControlPacket { *; }
-keep class com.omni.bridge.ControlPacket$* { *; }

# Keep NanoHTTPD embedded server entrypoints & custom HTTPS/HTTP subclass
-keep class fi.iki.elonen.NanoHTTPD { *; }
-keep class fi.iki.elonen.NanoHTTPD$* { *; }
-keep class com.omni.bridge.files.AuthenticatedNanoHttpServer { *; }

# Strip verbose debug logging in release APKs
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
