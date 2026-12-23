import com.android.build.api.dsl.Packaging
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.io.FileInputStream
import java.util.Properties

fun buildConfigString(value: String): String =
    "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "me.rerere.rikkahub"
    compileSdk = 37

    defaultConfig {
        applicationId = "excp.rikkahub.bot"
        minSdk = 26
        targetSdk = 37
        versionCode = providers.gradleProperty("botVersionCode").orNull?.toInt() ?: 193
        versionName = "2.5.24"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        // Official Termux bootstraps are compiled for /data/data/com.termux and cannot be
        // relocated into this app. Release builders must provide bootstraps compiled for the
        // exact application id and files/termux/usr prefix. The URL may use {package} and
        // {arch} placeholders.
        buildConfigField(
            "String",
            "TERMUX_BOOTSTRAP_URL_TEMPLATE",
            buildConfigString(providers.gradleProperty("termuxBootstrapUrlTemplate").orNull.orEmpty()),
        )
        buildConfigField(
            "String",
            "TERMUX_BOOTSTRAP_AARCH64_SHA256",
            buildConfigString(providers.gradleProperty("termuxBootstrapAarch64Sha256").orNull.orEmpty()),
        )
        buildConfigField(
            "String",
            "TERMUX_BOOTSTRAP_X86_64_SHA256",
            buildConfigString(providers.gradleProperty("termuxBootstrapX8664Sha256").orNull.orEmpty()),
        )
        // Dual-mode mandatory PRoot Core Rootfs delivery:
        // When `bundleCoreRootfs=true`, release/offline APKs bundle a compact ~50MB core rootfs
        // under `assets/workspace/rootfs-{arch}.tar.xz` (bash/rg/fd/jq/git/curl/ssh/zip/node/python3/uv).
        // Otherwise first-run onboarding downloads the prebuilt core rootfs from the URL below.
        buildConfigField(
            "boolean",
            "BUNDLE_CORE_ROOTFS",
            (providers.gradleProperty("bundleCoreRootfs").orNull?.toBooleanStrictOrNull() ?: false).toString(),
        )
        buildConfigField(
            "String",
            "CORE_ROOTFS_AARCH64_URL",
            buildConfigString(
                providers.gradleProperty("coreRootfsAarch64Url").orNull
                    ?: "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/aarch64/alpine-minirootfs-3.21.3-aarch64.tar.gz"
            ),
        )
        buildConfigField(
            "String",
            "CORE_ROOTFS_X86_64_URL",
            buildConfigString(
                providers.gradleProperty("coreRootfsX8664Url").orNull
                    ?: "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/x86_64/alpine-minirootfs-3.21.3-x86_64.tar.gz"
            ),
        )
        buildConfigField(
            "String",
            "CORE_ROOTFS_AARCH64_SHA256",
            buildConfigString(
                providers.gradleProperty("coreRootfsAarch64Sha256").orNull
                    ?: "ead8a4b37867bd19e7417dd078748e2312c0aea364403d96758d63ea8ff261ea"
            ),
        )
        buildConfigField(
            "String",
            "CORE_ROOTFS_X86_64_SHA256",
            buildConfigString(
                providers.gradleProperty("coreRootfsX8664Sha256").orNull
                    ?: "1a694899e406ce55d32334c47ac0b2efb6c06d7e878102d1840892ad44cd5239"
            ),
        )
    }

    splits {
        abi {
            // AppBundle tasks usually contain "bundle" in their name
            //noinspection WrongGradleMethod
            val isBuildingBundle = gradle.startParameter.taskNames.any { it.lowercase().contains("bundle") }
            isEnable = !isBuildingBundle
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = true
        }
    }

    signingConfigs {
        create("release") {
            val localProperties = Properties()
            val localPropertiesFile = rootProject.file("local.properties")

            if (localPropertiesFile.exists()) {
                localProperties.load(FileInputStream(localPropertiesFile))

                val storeFilePath = localProperties.getProperty("storeFile")
                val storePasswordValue = localProperties.getProperty("storePassword")
                val keyAliasValue = localProperties.getProperty("keyAlias")
                val keyPasswordValue = localProperties.getProperty("keyPassword")

                if (storeFilePath != null && storePasswordValue != null &&
                    keyAliasValue != null && keyPasswordValue != null
                ) {
                    storeFile = file(storeFilePath)
                    storePassword = storePasswordValue
                    keyAlias = keyAliasValue
                    keyPassword = keyPasswordValue
                }
            }
        }
        // Fixed debug signing keystore — when configured via local.properties,
        // all debug builds use the same signing key across CI runs, enabling
        // in-place updates without uninstall/reinstall. Falls back to the default
        // debug keystore when not configured (local development).
        create("debugFixed") {
            val debugLocalProperties = Properties()
            val debugLocalPropertiesFile = rootProject.file("local.properties")
            if (debugLocalPropertiesFile.exists()) {
                debugLocalProperties.load(FileInputStream(debugLocalPropertiesFile))
                val debugStoreFile = debugLocalProperties.getProperty("debugStoreFile")
                val debugStorePassword = debugLocalProperties.getProperty("debugStorePassword")
                val debugKeyAlias = debugLocalProperties.getProperty("debugKeyAlias")
                val debugKeyPassword = debugLocalProperties.getProperty("debugKeyPassword")
                if (debugStoreFile != null && debugStorePassword != null &&
                    debugKeyAlias != null && debugKeyPassword != null
                ) {
                    storeFile = file(debugStoreFile)
                    storePassword = debugStorePassword
                    keyAlias = debugKeyAlias
                    keyPassword = debugKeyPassword
                }
            }
        }
    }

    buildTypes {
        release {
            isDebuggable = false
            // CI signs the finished APKs separately; Gradle never receives the Bot private key.
            signingConfig = signingConfigs.getByName("release").takeIf { it.storeFile != null }
            optimization {
                enable = true
            }
            buildConfigField("String", "VERSION_NAME", "\"${android.defaultConfig.versionName}\"")
            buildConfigField("String", "VERSION_CODE", "\"${android.defaultConfig.versionCode}\"")
            buildConfigField("String", "UPDATE_API_URL", "\"\"")
        }
        debug {
            applicationIdSuffix = ".debug"
            // Use fixed debug signing when available (CI), otherwise default debug keystore.
            signingConfig = signingConfigs.getByName("debugFixed").takeIf { it.storeFile != null }
                ?: signingConfigs.getByName("debug")
            buildConfigField("String", "VERSION_NAME", "\"${android.defaultConfig.versionName}\"")
            buildConfigField("String", "VERSION_CODE", "\"${android.defaultConfig.versionCode}\"")
            buildConfigField("String", "UPDATE_API_URL", "\"\"")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
        // agent-keyboard IPC (IKeyboardApi.aidl + EditorInfoBundle.aidl) lives in src/main/aidl.
        aidl = true
    }
    sourceSets {
        getByName("androidTest").assets.directories.add("$projectDir/schemas")
    }
    androidResources {
        generateLocaleConfig = true
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += "lib/*/libtermux.so"
        }
    }
    lint {
        // FullBackupContent insists every <exclude> path lives under a previously
        // <include>'d root. Our backup_rules.xml + data_extraction_rules.xml use
        // include="upload/" + explicit excludes for databases / sharedpref /
        // datastore/ / known_hosts / browser-profile/ / local-models/ as
        // belt-and-suspenders defence: if anyone later adds a broader <include>
        // (e.g. domain="root"), the excludes still keep credentials and
        // multi-GB local LLM weights off the cloud-backup path. Lint reads that
        // pattern as redundant; the runtime accepts it. Keep the rules; mute
        // the check.
        disable.add("FullBackupContent")
    }
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions.optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
        compilerOptions.optIn.add("androidx.compose.material3.ExperimentalMaterial3ExpressiveApi")
        compilerOptions.optIn.add("androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi")
        compilerOptions.optIn.add("androidx.compose.animation.ExperimentalAnimationApi")
        compilerOptions.optIn.add("androidx.compose.animation.ExperimentalSharedTransitionApi")
        compilerOptions.optIn.add("androidx.compose.foundation.ExperimentalFoundationApi")
        compilerOptions.optIn.add("androidx.compose.foundation.layout.ExperimentalLayoutApi")
        compilerOptions.optIn.add("kotlin.uuid.ExperimentalUuidApi")
        compilerOptions.optIn.add("kotlin.time.ExperimentalTime")
        compilerOptions.optIn.add("kotlinx.coroutines.ExperimentalCoroutinesApi")
        // ExperimentalNavigation3Api was renamed/removed in newer navigation3 — opt-in is
        // no longer required and the marker class no longer exists in the runtime artifact.
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(
        project.layout.projectDirectory.file("compose_compiler_config.conf")
    )
}

tasks.register("buildAll") {
    dependsOn("assembleRelease", "bundleRelease")
    description = "Build both APK and AAB"
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.termux.terminal.view)
    implementation(libs.guava.listenablefuture)

    // Compose
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material3.adaptive)
    implementation(libs.androidx.material3.adaptive.layout)

    // Navigation 3
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.material3.adaptive.navigation3)


    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Image metadata extractor
    // https://github.com/drewnoakes/metadata-extractor
    implementation(libs.metadata.extractor)

    // Haze (background blur)
    implementation(libs.haze)
    implementation(libs.haze.blur)
    implementation(libs.haze.blur.material3)

    // koin
    implementation(platform(libs.koin.bom))
    implementation(libs.koin.android)
    implementation(libs.koin.compose)
    implementation(libs.koin.androidx.workmanager)

    // jetbrains markdown parser
    implementation(libs.jetbrains.markdown)

    // okhttp
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)
    implementation(libs.retrofit)
    implementation(libs.retrofit.serialization.json)

    // ktor client
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    // ucrop
    implementation(libs.ucrop)

    // pebble (template engine)
    implementation(libs.pebble)

    // java-diff-utils (unified diff)
    implementation(libs.diffutils)

    // coil
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)
    implementation(libs.coil.okhttp)
    implementation(libs.coil.svg)
    implementation(libs.coil.cache.control)

    // serialization
    implementation(libs.kotlinx.serialization.json)

    // YAML front matter
    implementation(libs.snakeyaml)

    // zxing
    implementation(libs.zxing.core)

    // quickie (qrcode scanner)
    implementation(libs.quickie.bundled)
    implementation(libs.barcode.scanning)
    implementation(libs.androidx.camera.core)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.paging)
    ksp(libs.androidx.room.compiler)

    // Paging3
    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)

    // Apache Commons Text
    implementation(libs.commons.text)

    // Toast (Sonner)
    implementation(libs.sonner)

    // Reorderable (https://github.com/Calvin-LL/Reorderable/)
    implementation(libs.reorderable)

    // lucide icons
    implementation(libs.lucide.icons)
    implementation(libs.huge.icons)

    // image viewer
    implementation(libs.image.viewer)

    // JLatexMath
    // https://github.com/rikkahub/jlatexmath-android
    implementation(libs.jlatexmath)
    implementation(libs.jlatexmath.font.greek)
    implementation(libs.jlatexmath.font.cyrillic)

    // mcp
    implementation(libs.modelcontextprotocol.kotlin.sdk)

    // jmDNS (mDNS/Bonjour for .local hostname)
    implementation(libs.jmdns)

    // SLF4J Android binding — routes Ktor/SLF4J logs to logcat
    implementation(libs.slf4j.api)
    implementation(libs.slf4j.android)

    // sqlite-android (requery SQLite for Android)
    implementation(libs.sqlite.android)

    // Google Play Services Location (FusedLocationProvider)
    implementation(libs.play.services.location)
    // kotlinx.coroutines.tasks.await for Task<*> (was previously transitive via Firebase)
    implementation(libs.kotlinx.coroutines.play.services)

    // AndroidX Biometric (BiometricPrompt)
    implementation(libs.androidx.biometric)

    // AndroidX Media — MediaSessionCompat, MediaButtonReceiver, NotificationCompat.MediaStyle
    implementation(libs.androidx.media)

    // AndroidX DocumentFile — Phase 25 SAF tree traversal for the ExternalStorage tools
    // (USB / SD / Downloads / cloud DocumentsProvider access via persisted tree grants).
    implementation(libs.androidx.documentfile)

    // modules
    implementation(project(":ai"))
    implementation(project(":local-llm"))
    implementation(project(":llama-cpp"))
    implementation(project(":web"))
    implementation(project(":document"))
    implementation(project(":highlight"))
    implementation(project(":search"))
    implementation(project(":speech"))
    implementation(project(":videogen"))
    implementation(project(":common"))
    implementation(project(":material3"))
    implementation(project(":workspace"))
    implementation(project(":oauth"))
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar", "*.aar"))))
    implementation(kotlin("reflect"))

    // Cron utilities (expression parsing & validation)
    implementation(libs.cron.utils)


    // tests
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    androidTestImplementation(libs.androidx.room.testing)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
