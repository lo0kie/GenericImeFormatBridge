# YukiHook KSP 生成入口（java_init.list 按名字实例化）与注解入口类。
-keep class com.lookie.genericime.GenericImeHookEntry_YukiHookXposedInit { *; }
-keep class com.lookie.genericime.GenericImeHookEntry { *; }

# AndroidManifest 按类名实例化的组件。
-keep class com.lookie.genericime.schema.SchemaImportReceiver { *; }
-keep class com.lookie.genericime.schema.SchemaImportProvider { *; }

# JNI 函数名前缀 Java_com_lookie_genericime_core_NativeBridge_* 依赖类与方法名。
-keep class com.lookie.genericime.core.NativeBridge { *; }

# 资源 id 类：与宿主资源 id 按名字解析的场景配套。
-keep class com.lookie.genericime.R { *; }
-keep class com.lookie.genericime.R$* { *; }

# 保留注解 / 泛型签名 / 内部类信息；不保留 SourceFile、LineNumberTable。
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod

-dontwarn kotlin.**
-dontwarn kotlinx.serialization.**
-keep class kotlinx.serialization.json.** { *; }
-keepclassmembers class **$$serializer { *; }

-assumenosideeffects class android.util.Log {
    public static int v(java.lang.String, java.lang.String);
    public static int v(java.lang.String, java.lang.String, java.lang.Throwable);
    public static int d(java.lang.String, java.lang.String);
    public static int d(java.lang.String, java.lang.String, java.lang.Throwable);
}
