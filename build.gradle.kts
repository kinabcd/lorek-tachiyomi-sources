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

// The Android compatibility layer and the Tachiyomi runtime of Suwayomi-Server
// are built along with the plugin (see third_party/suwayomi/README.md).
val suwayomi = "third_party/suwayomi"

sourceSets {
    main {
        java.srcDirs("$suwayomi/AndroidCompat/src/main/java", "$suwayomi/AndroidCompat/Config/src/main/java")
        kotlin.srcDirs(
            "$suwayomi/AndroidCompat/src/main/java",
            "$suwayomi/AndroidCompat/Config/src/main/java",
            "$suwayomi/server/src/main/kotlin",
        )
        resources.srcDirs("$suwayomi/AndroidCompat/src/main/resources")
    }
}

dependencies {
    implementation(libs.bundles.extension)
    implementation(libs.bundles.suwayomi)
    compileOnly(libs.xmlpull)
    implementation(libs.apksig)
    implementation(libs.htmlunit)
    compileOnly(libs.android.annotations)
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
        isZip64 = true
        manifest {
            attributes(
                "Main-Class" to application.mainClass.get(),
                "Implementation-Version" to project.version,
                "Multi-Release" to true, // needed for polyglot
            )
        }
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
        mergeServiceFiles("META-INF/services")
        dependencies {
            // As Suwayomi-Server does: the GraalVM js-community POMs put .pom
            // files on the classpath, which shadow cannot expand
            // (GradleUp/shadow#1716); the jars they bring are still shadowed.
            exclude(dependency("org.graalvm.js:js-community:.*"))
            exclude(dependency("org.graalvm.js:js:.*"))
        }
    }
}
