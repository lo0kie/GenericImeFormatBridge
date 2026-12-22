-keep class com.lookie.genericime.** { *; }
-keepattributes SourceFile,LineNumberTable
-keepattributes *Annotation*, InnerClasses
-dontwarn kotlinx.serialization.**
-keep class kotlinx.serialization.json.** { *; }
-keepclassmembers class **$$serializer { *; }
-keepclassmembers class com.lookie.genericime.core.GenericLog {
    public static void d(java.lang.String, java.lang.Throwable);
    public static void i(java.lang.String, java.lang.Throwable);
    public static void w(java.lang.String, java.lang.Throwable);
    public static void e(java.lang.String, java.lang.Throwable);
    public static void nativeI(java.lang.String);
    public static void nativeE(java.lang.String, java.lang.Throwable);
}
-assumenosideeffects class android.util.Log {
    public static int v(java.lang.String, java.lang.String);
    public static int v(java.lang.String, java.lang.String, java.lang.Throwable);
    public static int d(java.lang.String, java.lang.String);
    public static int d(java.lang.String, java.lang.String, java.lang.Throwable);
}
