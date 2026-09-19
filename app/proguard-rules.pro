# Room and Hilt generate code that R8 must not strip.
-keep class androidx.room.** { *; }
-keep class * extends androidx.room.RoomDatabase { *; }

# Bundled SQLite loads its native library by name via JNI.
-keep class androidx.sqlite.driver.bundled.** { *; }

# Keep line numbers so a stack trace shown on the Diagnostics screen is
# readable. There is no logcat under sideloaded distribution, so the on-screen
# trace is the only crash report that exists.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
