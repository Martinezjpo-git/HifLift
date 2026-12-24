# The decoder's native library looks these classes and their members up by name.
-keep class com.radzivon.bartoshyk.avif.** { *; }

# Room / WorkManager generated database and worker implementations are instantiated via reflection.
-keep class * extends androidx.room.RoomDatabase {
    public <init>();
}
-keep class androidx.work.impl.WorkDatabase_Impl {
    public <init>();
}
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
