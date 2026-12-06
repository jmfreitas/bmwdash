plugins {
    id("com.android.application")
}

// The dashboard page is the repository's index.html, packed into the app as an asset at build time.
abstract class CopyDashboard : DefaultTask() {
    @get:InputFile abstract val source: RegularFileProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val dir = outputDir.get().asFile
        dir.mkdirs()
        source.get().asFile.copyTo(File(dir, "index.html"), overwrite = true)
    }
}

val copyDashboard = tasks.register<CopyDashboard>("copyDashboard") {
    source.set(rootProject.file("../index.html"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyDashboard, CopyDashboard::outputDir)
    }
}

val ciBuildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "io.github.jmfreitas.bmwdash"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.jmfreitas.bmwdash"
        minSdk = 26
        targetSdk = 34
        versionCode = ciBuildNumber
        versionName = "1.0.$ciBuildNumber"
    }

    signingConfigs {
        // A fixed key kept in the repository, so every new APK installs over the previous one.
        // It is a debug key: fine for installing on your own phone, not for the Play Store.
        getByName("debug") {
            storeFile = file("bmwdash-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
