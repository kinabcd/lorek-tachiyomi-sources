rootProject.name = "lorek-tachiyomi-sources"

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
        // The Android stub jar of Suwayomi-Server (com.github.Suwayomi:android-jar)
        maven("https://github.com/Suwayomi/Suwayomi-Server/raw/android-jar/")
        maven("https://jitpack.io")
    }
}
