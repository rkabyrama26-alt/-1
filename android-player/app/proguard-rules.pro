-keepclassmembers class com.najm.screens.MainActivity$AndroidPlayerBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn androidx.media3.**
