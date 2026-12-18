# R8 rules for the release build.
# media3 and Compose ship their own consumer rules; these cover the rest.

# media3 uses reflection and optional codecs; silence warnings for classes
# that are referenced only by optional/annotation paths.
-dontwarn androidx.media3.**
-dontwarn org.checkerframework.**
-dontwarn javax.annotation.**

# Compose compiler-generated metadata and the runtime rely on a few
# reflective lookups; keep annotations and Compose's internal entry points.
-keepattributes *Annotation*
-keepattributes Signature
-keepattributes SourceFile,LineNumberTable
-dontwarn androidx.compose.**

# Kotlin coroutines / serialization metadata.
-dontwarn kotlinx.coroutines.**
-keepclassmembers class kotlin.Metadata { *; }
