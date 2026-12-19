import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.shadow)
    application
}

group = "lorek.tachiyomi"
version = "0.1.0"

kotlin {
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
    compilerOptions.jvmTarget = JvmTarget.fromTarget(libs.versions.jvmTarget.get())
}

dependencies {
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
    testImplementation(libs.kotlin.test)
}

application {
    mainClass = "lorek.tachiyomi.MainKt"
}

tasks {
    test {
        useJUnitPlatform()
    }
    shadowJar {
        archiveBaseName = "lorek-tachiyomi-sources"
        archiveClassifier = ""
        archiveVersion = ""
        mergeServiceFiles()
    }
}
