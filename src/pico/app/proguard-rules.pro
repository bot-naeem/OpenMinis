# Keep VirtualDisplay.main for Root app_process entry point
-keep class com.openminis.pico.VirtualDisplay {
    public static void main(java.lang.String[]);
}
-dontwarn android.app.ActivityThread
-dontwarn android.os.ServiceManager
