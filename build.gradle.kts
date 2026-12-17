buildscript {
    dependencies {
        // AGP 9 uses built-in Kotlin; pin a Kotlin compiler new enough for avif-coder's metadata.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
}
