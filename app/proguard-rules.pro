# Shrink only: names are kept so crash reports stay readable.
-dontobfuscate
# MuPDF calls back into these classes from native code by name.
-keep class com.artifex.mupdf.fitz.** { *; }
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
# PDFBox is used for encryption only. JPEG 2000 rendering uses MuPDF.
-dontwarn com.gemalto.jp2.JP2Decoder
-dontwarn com.gemalto.jp2.JP2Encoder
