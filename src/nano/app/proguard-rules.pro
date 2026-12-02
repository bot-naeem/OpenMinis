# Keep VirtualDisplayServer entry point invoked via Root app_process
-keep class com.minis.app.display.VirtualDisplayServer {
    public static void main(java.lang.String[]);
}
-keep class com.minis.core.VirtualDisplayProtocol { *; }

# Keep kotlinx.serialization serializers
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class com.minis.core.** {
    *** Companion;
}
-keepclasseswithmembers class com.minis.core.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# OkHttp optional platform classes
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
