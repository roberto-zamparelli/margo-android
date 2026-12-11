# MuPDF's native library calls back into its Java classes by name (JNI): keep them whole.
-keep class com.artifex.mupdf.fitz.** { *; }
-dontwarn com.artifex.mupdf.**
