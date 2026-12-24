# Preserve source file and line numbers for readable crash stack traces.
-keepattributes SourceFile,LineNumberTable

# Preserve enum values() / valueOf(String) across all STmini modules (used for serialization/deserialization).
-keepclassmembers enum com.stmini.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Preserve WebView JavaScript bridge methods.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# kotlinx.serialization standard keep rules.
-keepattributes *Annotation*,InnerClasses
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class ** {
    public static ** INSTANCE;
}
-keepclassmembers class <1> {
    public static <1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Targeted warnings suppression for optional JVM-only dependencies referenced by OkHttp / Okio / Coroutines.
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn java.lang.instrument.**
