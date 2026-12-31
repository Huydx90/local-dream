# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

-keep class io.moyuru.cropify.CropifyState {
    private androidx.compose.runtime.MutableState frameRect$delegate;
    private androidx.compose.runtime.MutableState imageRect$delegate;
}

# sherpa-onnx reads its config objects from native code, by field and method name.
-keep class com.k2fsa.sherpa.onnx.** { *; }

# Called from native code as invoke([F)Ljava/lang/Integer;
-keep class io.github.xororz.localdream.audio.KokoroRuntime$SamplesCallback {
    public java.lang.Integer invoke(float[]);
    public java.lang.Object invoke(java.lang.Object);
}

# Ktor looks for a desktop debugger through a class Android does not have, and
# catches its absence.
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean
