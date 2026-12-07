# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.kts.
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

-dontobfuscate
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,*Annotation*

-keep class dev.doubledot.doki.** { *; }

-keep class me.timschneeberger.hiddenapi_impl.** { *; }
-keep class dev.rikka.shizuku.** { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.server.** { *; }
-keep class org.lsposed.hiddenapibypass.** { *; }
-keep class me.timschneeberger.rootlessjamesdsp.service.ShizukuSubmixUserService { *; }

-keep,allowoptimization class me.timschneeberger.rootlessjamesdsp.interop.** { *; }
-keep,allowoptimization class me.timschneeberger.rootlessjamesdsp.fragment.** { *; }
-keep,allowoptimization class me.timschneeberger.rootlessjamesdsp.preference.** { *; }
-keep,allowoptimization class me.timschneeberger.rootlessjamesdsp.view.** { *; }
-keep,allowoptimization class me.timschneeberger.rootlessjamesdsp.editor.** { *; }
-keep class kotlin.Metadata { *; }
-keep class me.timschneeberger.rootlessjamesdsp.liveprog.** { *; }
-keep class me.timschneeberger.rootlessjamesdsp.model.** { *; }
-keep class me.timschneeberger.rootlessjamesdsp.utils.ProfileManager$* { *; }

-keep class * implements java.io.Serializable { *; }
-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
    private static final java.io.ObjectStreamField[] serialPersistentFields;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}

-keepclasseswithmembernames class * {
    native <methods>;
}

-keepclasseswithmembernames class * {
    public <init>(android.content.Context, android.util.AttributeSet);
}

-keepclasseswithmembernames class * {
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Retrofit / Gson / Kotlinx Serialization safety
-keepattributes Exceptions
-keepclassmembers,allowshrinking,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keep,includedescriptorclasses class me.timschneeberger.rootlessjamesdsp.**$$serializer { *; }
-keepclassmembers class me.timschneeberger.rootlessjamesdsp.** {
    *** Companion;
}

# Silence optional/compile-only warnings cleanly
-dontwarn java.lang.invoke.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn javax.annotation.**
-dontwarn kotlin.reflect.**
-dontwarn sun.misc.Unsafe
-dontwarn android.os.**
-dontwarn android.media.**
-dontwarn android.permission.IPermissionManager
-dontwarn android.permission.IPermissionManager$Stub
-dontwarn com.android.internal.app.IAppOpsService
-dontwarn com.android.internal.app.IAppOpsService$Stub
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn com.google.firebase.**
-dontwarn org.slf4j.**
