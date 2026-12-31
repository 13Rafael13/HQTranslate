# Keep ML Kit OCR, Translate, Language ID, and common runtime classes
-keep class com.google.mlkit.vision.text.** { *; }
-keep class com.google.mlkit.nl.translate.** { *; }
-keep class com.google.mlkit.nl.languageid.** { *; }
-keep class com.google.mlkit.common.** { *; }

# Keep Google Play Services & Kotlin Coroutines runtime hooks
-keep class com.google.android.gms.common.** { *; }
-keepclassmembers class kotlinx.coroutines.** { volatile <fields>; }

# Suppress compile-only annotation warnings during R8 shrinking
-dontwarn com.google.errorprone.**
-dontwarn javax.annotation.**

# Keep MediaPipe tasks-genai (loaded on-demand for Stage 2 SRT revision)
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**
-dontwarn javax.lang.model.**
-dontwarn com.google.auto.value.**
-dontwarn autovalue.shaded.**

