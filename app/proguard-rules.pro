-keep class com.tom_roush.pdfbox.** { *; }
-keep class com.tom_roush.fontbox.** { *; }
-keep class com.tom_roush.harmony.** { *; }
-dontwarn java.awt.**
-dontwarn javax.swing.**
-dontwarn org.bouncycastle.**
# PDFBox JPXFilter optionally uses Gemalto's JPEG2000 codec when present; it is
# not bundled, so those encode/decode paths are simply unavailable (as in debug).
-dontwarn com.gemalto.jp2.**
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
