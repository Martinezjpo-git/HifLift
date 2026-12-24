# The decoder's native library looks these classes and their members up by name.
-keep class com.radzivon.bartoshyk.avif.** { *; }

# Room instantiates generated *_Impl database classes (including WorkManager's WorkDatabase_Impl)
# via Class.forName(...).getDeclaredConstructor().newInstance(). R8 full mode strips <init>().
-keep class * extends androidx.room.RoomDatabase {
    public <init>();
}
-keep class androidx.work.impl.WorkDatabase_Impl {
    public <init>();
}

