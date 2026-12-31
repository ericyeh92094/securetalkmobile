# ProGuard rules for SherpaOnnx

# Keep all native methods and their containing classes
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep the JNI-wrapped classes
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.securetalk_android.app.Qwen3Summary { *; }
-keep class com.securetalk_android.app.Qwen3SummaryConfig { *; }
-keep class com.securetalk_android.app.Qwen3SummaryRequest { *; }
-keep class com.securetalk_android.app.Qwen3SummaryResult { *; }
-keep class com.securetalk_android.app.Qwen3SummaryProgressCallback { *; }
-keep class com.securetalk_android.app.PcmAudio { *; }

# Keep GSON data classes to prevent field renaming during serialization
-keep class com.securetalk_android.app.ActivityItem { *; }
-keep class com.securetalk_android.app.ActivityGeneratedFile { *; }
-keep class com.securetalk_android.app.ActivityType { *; }
-keep class com.securetalk_android.app.ActivityGeneratedFileKind { *; }

# ---------------------------------------------------------------------------
# Gson / TypeToken
#
# Fixes runtime crash:
#   java.lang.IllegalStateException: TypeToken must be created with a type
#   argument: new TypeToken<...>() {}; When using code shrinkers (ProGuard,
#   R8, ...) make sure that generic signatures are preserved.
#
# `Signature` carries the parameterized type info that
# `TypeToken.getTypeTokenTypeArgument()` reads at runtime. `InnerClasses`
# and `EnclosingMethod` are required so anonymous `TypeToken` subclasses
# (e.g. `object : TypeToken<List<ActivityItem>>() {}`) resolve properly.
# ---------------------------------------------------------------------------
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes *Annotation*, RuntimeVisibleAnnotations, AnnotationDefault

# Keep GSON related internal classes if needed
-keep class com.google.gson.** { *; }
-keep class com.google.gson.reflect.TypeToken { *; }
# Preserve every anonymous TypeToken subclass so its Signature survives R8.
-keep class * extends com.google.gson.reflect.TypeToken

-dontwarn sun.misc.**

# Keep AndroidX and other library essentials if R8 is too aggressive
-keep class androidx.core.content.FileProvider { *; }

# ---------------------------------------------------------------------------
# WorkManager / Room-generated implementation classes.
# Without these keeps, R8 in release mode strips or renames
# `WorkDatabase_Impl` and the auto-generated dao classes, causing
# `androidx.startup.InitializationProvider` to crash with:
#   "Failed to create an instance of class
#    androidx.work.impl.WorkDatabase.canonicalName"
# right after process bind (before MainActivity ever runs).
# ---------------------------------------------------------------------------
-keep class androidx.work.** { *; }
-keep interface androidx.work.** { *; }
-keep class * extends androidx.work.Worker
-keep class * extends androidx.work.ListenableWorker
-keep class * extends androidx.work.RxWorker

# Room generates `<DatabaseName>_Impl` classes reflectively at runtime.
-keep class androidx.room.RoomDatabase { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class **_Impl { *; }
-keepclassmembers class * extends androidx.room.RoomDatabase {
    <init>();
}
-keepclasseswithmembers class * {
    @androidx.room.* <methods>;
}
-dontwarn androidx.work.**
-dontwarn androidx.room.**

# App Startup uses reflection to instantiate Initializer classes listed in the
# manifest InitializationProvider metadata.
-keep class * implements androidx.startup.Initializer { *; }

# Keep ML Kit classes
-keep class com.google.mlkit.** { *; }
