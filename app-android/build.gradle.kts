plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.sqldelight)
}

android {
    namespace = "io.github.wellnoted.batchwise"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.wellnoted.batchwise"
        minSdk = 26
        targetSdk = 37
        versionCode = 6
        versionName = "0.5.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    androidResources {
        // foods.sqlite is copied out on first run; keep it uncompressed so the copy is a straight stream.
        noCompress += "sqlite"
    }

    sourceSets["test"].kotlin.directories.add("../core/src/propertyTesting/kotlin")

    testOptions {
        unitTests.isReturnDefaultValues = true
        // The screen tests draw the app with its own theme, strings and food database.
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.maxHeapSize = "2g" }
    }
}

kotlin {
    jvmToolchain(17)
}

sqldelight {
    databases {
        create("AppDatabase") {
            packageName.set("io.github.wellnoted.batchwise.db")
        }
    }
}

// Android loads the bundled SQLite from the APK. The screen tests run on the JVM, which needs the library's desktop build.
val sqliteForTests: Configuration by configurations.creating
val sqliteNatives by tasks.registering(Sync::class) {
    from(sqliteForTests.elements.map { jars -> jars.map { zipTree(it) } })
    include("natives/**")
    into(layout.buildDirectory.dir("sqlite-natives"))
}
tasks.withType<Test>().configureEach {
    // Robolectric fetches its Android jar itself, and Maven Central turns CI machines away often enough to fail the build.
    systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
    dependsOn(sqliteNatives)
    val os = System.getProperty("os.name").lowercase().let { if (it.startsWith("windows")) "windows" else if (it.startsWith("mac")) "osx" else "linux" }
    val cpu = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "x64"
    jvmArgs("-Djava.library.path=" + layout.buildDirectory.dir("sqlite-natives/natives/${os}_$cpu").get().asFile)
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.exifinterface)

    implementation(libs.sqldelight.android.driver)
    implementation(libs.sqldelight.coroutines)
    // The USDA database uses FTS5, which Android's system SQLite doesn't ship. The bundled build has it.
    implementation(libs.androidx.sqlite)
    implementation(libs.androidx.sqlite.bundled)

    implementation(libs.coil.compose)
    // Pairing: draw the QR another phone scans, and scan one (Google's code scanner needs no camera permission).
    implementation(libs.qrcodegen)
    implementation(libs.play.services.code.scanner)
    // In-app assistant: Claude through the official SDK; OpenAI, Gemini and Ollama over their HTTP APIs.
    implementation(libs.anthropic.java)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    sqliteForTests("androidx.sqlite:sqlite-bundled-jvm:${libs.versions.androidx.sqlite.get()}@jar")
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.junit)
    testImplementation(libs.sqldelight.sqlite.driver)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.kotlinx.coroutines.test)
    // Sync tests run the real server in-process and talk to it over HTTP.
    testImplementation(project(":server"))
    testImplementation(platform(libs.ktor.bom))
    testImplementation(libs.ktor.server.cio)
}
