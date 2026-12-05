# Preserve WebView JavascriptInterface bridge methods
-keepattributes JavascriptInterface,*Annotation*,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Silence optional JVM TLS provider warnings from OkHttp
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

-keep class androidx.core.content.FileProvider { *; }
