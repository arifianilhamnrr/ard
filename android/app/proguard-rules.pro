# Keep JNI entrypoints & callbacks invoked from libard_core.so
-keep class com.ard.client.ArdCore { *; }
-keep interface com.ard.client.StreamCallback { *; }
-keep class * implements com.ard.client.StreamCallback {
    public void onConnected(java.lang.String);
    public void onStreamConfig(int, int, int, java.lang.String, int, int, int, int);
    public void onVideoFrame(byte[], long, boolean, int, int);
    public void onAudioConfig(java.lang.String, int, int, int);
    public void onAudioFrame(byte[], long);
    public void onStats(int, int, int);
    public void onHostStats(float, float, float, int);
    public void onDisconnected(java.lang.String);
}

# Sunshine streaming: JNI entrypoints and the callbacks libard_core.so invokes by name
-keep class com.ard.client.moonlight.MoonlightBridge { *; }
-keep interface com.ard.client.moonlight.MoonlightBridge$Listener { *; }
-keep class * implements com.ard.client.moonlight.MoonlightBridge$Listener { *; }

-dontwarn kotlin.jvm.internal.**
-dontwarn kotlinx.coroutines.**
