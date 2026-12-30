import java.util.Properties

val isFullBuild: Boolean =
    try {
        extra["isFullBuild"] == "true"
    } catch (e: Exception) {
        false
    }

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.sentry.gradle)
    alias(libs.plugins.compose.compiler)
}

android {
    val abis = arrayOf("armeabi-v7a", "arm64-v8a", "x86_64")

    namespace = "com.maxrave.simpmusic"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.maxrave.simpmusic"
        minSdk = 26
        targetSdk = 36
        versionCode =
            libs.versions.version.code
                .get()
                .toInt()
        // SimpMusic Fix: <upstream version>-fix.<workflow run number> on the build server, e.g.
        // 2.9.0-fix.16 (here and not in the version catalog, whose name the desktop MSI must parse).
        versionName =
            libs.versions.version.name
                .get() + ((System.getenv("FIX_NUMBER") ?: System.getenv("GITHUB_RUN_NUMBER"))?.let { "-fix.$it" } ?: "")
        vectorDrawables.useSupportLibrary = true
        multiDexEnabled = true

        @Suppress("UnstableApiUsage")
        androidResources {
            localeFilters +=
                listOf(
                    "en",
                    "vi",
                    "it",
                    "de",
                    "ru",
                    "tr",
                    "fi",
                    "pl",
                    "pt",
                    "fr",
                    "es",
                    "zh-rCN",
                    "id",
                    "in",
                    "ar",
                    "ja",
                    "zh-rTW",
                    "uk",
                    "iw",
                    "az",
                    "hi",
                    "th",
                    "nl",
                    "ko",
                    "ca",
                    "fa",
                    "bg",
                    "sv",
                    "hr",
                )
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters.add("x86_64")
            abiFilters.add("armeabi-v7a")
            abiFilters.add("arm64-v8a")
        }
    }

    bundle {
        language {
            enableSplit = false
        }
    }

    // SimpMusic Fix: release builds are signed with the same key as the debug builds before them
    // (the build server writes it to ~/.android/debug.keystore), so they install over them.
    signingConfigs {
        create("fix") {
            storeFile = file("${System.getProperty("user.home")}/.android/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    lint {
        // The build server builds; it does not lint.
        checkReleaseBuilds = false
        abortOnError = false
    }

    buildTypes {
        release {
            // SimpMusic Fix: a non-debuggable build with the debug builds' id, version suffix and key,
            // so it installs over them. R8 shrinks it with upstream's own release rules plus the
            // fork's (proguard-rules.pro, "SimpMusic Fix" section; names are not obfuscated): ~1-2
            // dex files instead of ~12, so Android installs (verifies/compiles) it much faster.
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
            signingConfig = signingConfigs.getByName("fix")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            splits {
                abi {
                    isEnable = true
                    reset()
                    isUniversalApk = true
                    include(*abis)
                }
            }
        }
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    // enable view binding
    buildFeatures {
        viewBinding = true
        compose = true
        buildConfig = true
    }
    packaging {
        // SimpMusic Fix: native libraries stored uncompressed and page-aligned in the APK
        // (extractNativeLibs=false), so the installer maps them in place instead of unpacking
        // ~34 MB of .so files on every update.
        jniLibs.useLegacyPackaging = false
        // SimpMusic Fix: with -Pfix.storedDex=true (set by CI once the installed app's updater
        // understands byte-level patches), dex files are stored uncompressed too, so a patch can
        // diff them byte for byte (a few MB instead of the whole compressed dex) and the installer
        // does not have to unpack them.
        if (project.findProperty("fix.storedDex") == "true") dex.useLegacyPackaging = false
        // SimpMusic Fix: rive-android and ffmpeg-kit both ship the NDK's libc++_shared.so.
        jniLibs.pickFirsts += "lib/**/libc++_shared.so"
        jniLibs.excludes +=
            listOf(
                "META-INF/META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/license.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/notice.txt",
                "META-INF/ASL2.0",
                "META-INF/asm-license.txt",
                "META-INF/notice",
                "META-INF/*.kotlin_module",
            )
        resources {
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            // kuromoji ships the SAME META-INF/CONTRIBUTORS.md and META-INF/LICENSE.md in both
            // kuromoji-ipadic and the kuromoji-core it depends on, and mergeDebugJavaResource
            // refuses to pick between two files at one path. Excluded by pattern rather than by
            // name: dropping only CONTRIBUTORS.md moves the failure to LICENSE.md on the next
            // build. Nothing here is code — these are documentation files.
            excludes += "META-INF/*.md"
            // kuromoji's ipadic dictionary is ~13 MB of .bin resources — the whole reason the APK
            // grew by 14.4 MB. Android fetches the same eight files on demand instead (see
            // KuromojiDictionary in lyricsService androidMain), so the classpath copies are
            // dropped here. Desktop is untouched: its jars keep the resources and kuromoji's
            // default classpath resolver keeps working there.
            excludes += "com/atilika/kuromoji/ipadic/*.bin"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugaring)
    val debugImplementation = "debugImplementation"
    debugImplementation(libs.ui.tooling)
    implementation(libs.activity.compose)

    // Custom Activity On Crash
    implementation(libs.customactivityoncrash)

    // Easy Permissions
    implementation(libs.easypermissions)

    // Legacy Support
    implementation(libs.legacy.support.v4)
    // Coroutines
    implementation(libs.coroutines.android)

    // Glance
    implementation(libs.glance)
    implementation(libs.glance.appwidget)
    implementation(libs.glance.material3)

    implementation(projects.composeApp)
    implementation(projects.data)
    // The blog feed check goes through the app's network settings (getEngine).
    implementation(projects.ktorExt)

    if (isFullBuild) {
        implementation(projects.crashlytics)
    } else {
        implementation(projects.crashlyticsEmpty)
    }
}

sentry {
    org.set("simpmusic")
    projectName.set("android")
    ignoredFlavors.set(setOf("foss"))
    ignoredBuildTypes.set(setOf("debug"))
    autoInstallation.enabled = false
    if (isFullBuild) {
        val token =
            try {
                println("Full build detected, enabling Sentry Auth Token")
                val properties = Properties()
                properties.load(rootProject.file("local.properties").inputStream())
                properties.getProperty("SENTRY_AUTH_TOKEN")
            } catch (e: Exception) {
                println("Failed to load SENTRY_AUTH_TOKEN from local.properties: ${e.message}")
                null
            }
        authToken.set(token ?: "")
        includeProguardMapping.set(true)
        // Pull requests from forks get no secrets: build without uploading instead of failing on a 401.
        autoUploadProguardMapping.set(!token.isNullOrBlank())
    } else {
        includeProguardMapping.set(false)
        autoUploadProguardMapping.set(false)
        uploadNativeSymbols.set(false)
        includeDependenciesReport.set(false)
        includeSourceContext.set(false)
        includeNativeSources.set(false)
        // FOSS ships no Sentry SDK: injected AppStartMetrics calls crash it at launch.
        tracingInstrumentation.enabled.set(false)
    }
    telemetry.set(false)
}

if (!isFullBuild) {
    abstract class CleanSentryMetaTask : DefaultTask() {
        @get:InputFiles
        abstract val assetDirectories: ConfigurableFileCollection

        @get:Internal
        abstract val buildDirectory: DirectoryProperty

        @TaskAction
        fun execute() {
            assetDirectories.forEach { assetDir ->
                val sentryFile = File(assetDir, "sentry-debug-meta.properties")
                if (sentryFile.exists()) {
                    sentryFile.delete()
                    println("Deleted: ${sentryFile.absolutePath}")
                }
            }

            val dirName = "release/mergeReleaseAssets"
            val injectDirName = "release/injectSentryDebugMetaPropertiesIntoAssetsRelease"
            println("Cleaning Sentry meta files in build directories")
            println("Build directory: ${buildDirectory.asFile.get().absolutePath}")

            val buildAssetsDir = File(buildDirectory.asFile.get(), "intermediates/assets/$dirName")
            println("Checking directory buildAssetsDir: ${buildAssetsDir.absolutePath}")
            val sentryFile = File(buildAssetsDir, "sentry-debug-meta.properties")
            if (sentryFile.exists()) {
                sentryFile.delete()
                println("Deleted: ${sentryFile.absolutePath}")
            }

            val injectBuildAssetsDir = File(buildDirectory.asFile.get(), "intermediates/assets/$injectDirName")
            println("Checking directory injectBuildAssetsDir: ${injectBuildAssetsDir.absolutePath}")
            val injectSentryFile = File(injectBuildAssetsDir, "sentry-debug-meta.properties")
            if (injectSentryFile.exists()) {
                injectSentryFile.delete()
                println("Deleted: ${injectSentryFile.absolutePath}")
                val sentryFile = File(injectBuildAssetsDir, "sentry-debug-meta.properties")
                sentryFile.writeText("")
                println("✓ Overwritten: ${sentryFile.absolutePath}")
            }
        }
    }

    val cleanSentryMetaTask =
        tasks.register<CleanSentryMetaTask>("cleanSentryMetaForRelease") {
            assetDirectories.from(android.sourceSets.flatMap { it.assets.directories })
            buildDirectory.set(layout.buildDirectory)
        }
    // Lazy on purpose: whenTaskAdded creates every task as it is registered, and AGP 9.5.0's
    // Compose Preview task throws while it is created unless unit tests include Android resources.
    tasks.named { it.contains("injectSentryDebugMetaPropertiesIntoAssetsRelease") }.configureEach {
        finalizedBy(cleanSentryMetaTask)
    }
}