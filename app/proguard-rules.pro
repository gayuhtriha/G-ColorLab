# ==============================================================================
# G-ColorLab Production R8 / ProGuard Hardening Rules (5+ Year Longevity)
# ==============================================================================

-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# 1. Room v2 Database, Entities, and DAOs
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class com.example.data.** { *; }
-keep class com.example.data.*Entity { *; }
-keep @androidx.room.Dao interface com.example.data.** { *; }
-keep class com.example.data.*_Impl { *; }

# 2. Core Domain, Enum Serialization & API 34+ Gainmap Helper (Vault .gclab + Optical Engine)
-keep class com.example.model.** { *; }
-keepclassmembers enum com.example.model.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keep class com.example.engine.UltraHdrGainmapHelper** { *; }
-keep class com.example.ai.** { *; }

# 3. Firebase AI Logic, App Check, & Reflective Firebase Remote Config Bridge
-keep class com.google.firebase.ai.** { *; }
-keep class com.google.firebase.appcheck.** { *; }
-keep class com.google.firebase.remoteconfig.** { *; }
-keep class com.google.android.gms.tasks.** { *; }
-dontwarn com.google.firebase.remoteconfig.**

# 4. Kotlinx Serialization & Coroutines
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class ** {
    @kotlinx.serialization.Serializable <fields>;
}
-keepclassmembers class ** {
    public static ** Companion;
    public ** serializer();
}

# 5. Native Camera2, CameraX Interop & ExifInterface
-keep class android.hardware.camera2.** { *; }
-keep class androidx.camera.** { *; }
-dontwarn androidx.camera.**
-keep class android.media.ExifInterface { *; }
