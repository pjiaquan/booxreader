plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.android)
    alias(libs.plugins.jetbrains.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    // 注意：Room 已移至 :shared（KSP 只在 shared 執行）；:app 不需 KSP plugin。
    // 保留會把 Phase 1 之前遺留在 app/build/generated/ksp 的過期 *_Impl.kt 當成來源編譯，
    // 導致 R8 出現重複類別（UserDao_Impl$3 defined multiple times）。
}

import java.io.File
import java.io.FileInputStream
import java.util.Base64
import java.util.Properties

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}

val storeFileFromEnv: File? = run {
    val encoded = System.getenv("STORE_FILE") ?: return@run null
    val keystoreDir = rootProject.layout.buildDirectory.dir("keystore").get().asFile
    keystoreDir.mkdirs()

    try {
        val decoded = Base64.getDecoder().decode(encoded)
        val outFile = File(keystoreDir, "release.keystore")
        outFile.writeBytes(decoded)
        outFile
    } catch (_: IllegalArgumentException) {
        // If the env var is not Base64, treat it as a path.
        val pathFile = rootProject.file(encoded)
        if (pathFile.exists()) pathFile else null
    }
}

val pocketbaseUrl: String = (project.findProperty("POCKETBASE_URL") as String?)
    ?: System.getenv("POCKETBASE_URL")
    ?: "https://pocket.risc-v.tw"

val r2Endpoint: String = (project.findProperty("R2_ENDPOINT") as String?)
    ?: System.getenv("R2_ENDPOINT")
    ?: "https://ce0369afcd76de7fb2f8c866d743552e.r2.cloudflarestorage.com"

val r2Bucket: String = (project.findProperty("R2_BUCKET") as String?)
    ?: System.getenv("R2_BUCKET")
    ?: "booxreader"

val r2AccessKey: String = (project.findProperty("R2_ACCESS_KEY") as String?)
    ?: System.getenv("R2_ACCESS_KEY")
    ?: ""

val r2SecretKey: String = (project.findProperty("R2_SECRET_KEY") as String?)
    ?: System.getenv("R2_SECRET_KEY")
    ?: ""

android {
    namespace = "my.hinoki.booxreader"
    compileSdk = 36

    buildFeatures {
        buildConfig = true
    }

    val releaseSigningConfig = signingConfigs.create("release") {
        keyAlias = System.getenv("KEY_ALIAS") ?: keystoreProperties["keyAlias"] as String?
        keyPassword = System.getenv("KEY_ALIAS_PASSWORD") ?: keystoreProperties["keyPassword"] as String?

        val storeFileName = keystoreProperties["storeFile"] as String?

        storeFile = storeFileFromEnv ?: storeFileName?.let { file(it) }

        storePassword = System.getenv("KEYSTORE_PASSWORD") ?: keystoreProperties["storePassword"] as String?
    }

    val hasReleaseKeystore = releaseSigningConfig.storeFile != null
    if (!hasReleaseKeystore) {
        logger.lifecycle("Release keystore not configured; release builds will fail until a keystore is provided.")
    }

    val isReleaseTaskRequested = gradle.startParameter.taskNames.any { task ->
        task.contains("Release", ignoreCase = true)
    }
    if (isReleaseTaskRequested && !hasReleaseKeystore) {
        throw GradleException(
            "Release signing is not configured. " +
                "Configure keystore.properties or STORE_FILE/KEY* environment variables so existing users can upgrade."
        )
    }

    defaultConfig {
        applicationId = "my.hinoki.booxreader"
        minSdk = 24
        targetSdk = 36
        versionCode = 296
        versionName = "1.1.295"

        buildConfigField("String", "POCKETBASE_URL", "\"$pocketbaseUrl\"")
        buildConfigField("String", "R2_ENDPOINT", "\"$r2Endpoint\"")
        buildConfigField("String", "R2_BUCKET", "\"$r2Bucket\"")
        // Keys removed for security
        buildConfigField("String", "R2_ACCESS_KEY", "\"\"")
        buildConfigField("String", "R2_SECRET_KEY", "\"\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
        androidResources {
            localeFilters += listOf("en", "zh", "zh-rTW")
        }
        ndk {
            abiFilters.addAll(listOf("armeabi-v7a", "arm64-v8a"))
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("github") {
            dimension = "distribution"
            buildConfigField("boolean", "ENABLE_SELF_UPDATE", "true")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "ENABLE_SELF_UPDATE", "false")
        }
    }

    buildTypes {
        debug {
            // Use release signing config for debug to match release signing keys if needed
            // signingConfig = signingConfigs.getByName("release")
        }
        release {
            signingConfig = releaseSigningConfig
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
        isCoreLibraryDesugaringEnabled = true
    }

    kotlin {
        jvmToolchain(21)
    }

    buildFeatures {
        viewBinding = true
        compose = true
    }

    lint {
        // 既有債務記錄在 baseline，不阻擋本機開發；之後新增的 error 會讓 CI 的 lint 任務失敗。
        baseline = file("lint-baseline.xml")
        abortOnError = true
        // release 的 lintVital 需要簽章設定才能執行，改由 CI 的 lint 任務統一判準。
        checkReleaseBuilds = false
        disable += "FlowOperatorInvokedInComposition"
        disable += "StateFlowValueCalledInComposition"
        disable += "CoroutineCreationDuringComposition" // Workaround for lint crash with Kotlin 2.1.0 metadata
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

tasks.withType<Test>().configureEach {
    forkEvery = 10
}


configurations.all {
    exclude(group = "com.intellij", module = "annotations")
}

// Task to increment version code for closed beta deployment
tasks.register("incrementVersionCode") {
    doLast {
        val buildFile = rootProject.file("app/build.gradle.kts")
        val lines = buildFile.readLines()

        var updated = false
        val newLines = lines.map { line ->
            when {
                line.trim().matches(Regex("""versionCode\s*=\s*\d+""")) -> {
                    val current = line.trim().split(Regex("""\s*=\s*"""))[1].trim().toInt()
                    val newVersion = current + 1
                    println("Incremented versionCode: $current -> $newVersion")
                    line.replace(Regex("""\d+"""), newVersion.toString()).also { updated = true }
                }
                line.trim().matches(Regex("""versionName\s*=\s*"[0-9]+\.[0-9]+\.[0-9]+"""")) -> {
                    val current = line.trim().split(Regex("""\s*=\s*"""))[1].trim().replace("\"", "")
                    val parts = current.split(".")
                    val newVersion = "${parts[0]}.${parts[1]}.${parts[2].toInt() + 1}"
                    println("Incremented versionName: $current -> $newVersion")
                    line.replace(Regex(""""[0-9]+\.[0-9]+\.[0-9]+""""), "\"$newVersion\"").also { updated = true }
                }
                else -> line
            }
        }

        if (updated) {
            buildFile.writeText(newLines.joinToString("\n"))
        } else {
            throw GradleException("Could not find versionCode or versionName in build.gradle.kts")
        }
    }
}

dependencies {
    // --- Shared KMP module (pure data layer code) ---
    implementation(project(":shared"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)

    // --- Readium Kotlin Toolkit ---
    implementation(libs.readium.shared)
    implementation(libs.readium.streamer)

    // Room 已移至 :shared KMP 模組（此處由 :shared androidMain 傳遞提供）

    // --- Lifecycle ---
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.livedata.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.fragment.ktx)

    // --- OkHttp + Gson ---
    implementation(libs.squareup.okhttp)

    implementation(libs.squareup.okhttp.sse)

    // --- UI / Material ---
    implementation(libs.google.material)
    implementation(libs.markwon.core)
    implementation(libs.markwon.ext.tables)
    implementation(libs.markwon.ext.latex)
    implementation(libs.markwon.inline.parser)

    // --- Chinese Conversion ---
    implementation(libs.opencc4j)

    // --- Auth & Security ---
    implementation(libs.androidx.security.crypto)
    implementation(libs.play.services.auth)

    // --- Cloudflare R2 (S3) - REMOVED, Replaced by Supabase Storage REST ---
    // implementation(libs.aws.sdk.s3)
    implementation(libs.kotlinx.datetime)

    // --- JDK Desugaring ---
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    // --- AndroidX Core & Compose dependencies ---
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.androidx.work.runtime.ktx)

    // --- Testing ---
    testImplementation(libs.junit)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockito.kotlin)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.json)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.squareup.okhttp.mockwebserver)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.uiautomator)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)

    constraints {
        implementation(libs.kotlinx.datetime) {
            version { strictly(libs.versions.kotlinxDatetime.get()) }
            because("Readium 3.1.2 expects kotlinx-datetime 0.7.x APIs (kotlin.time.Instant)")
        }
    }

}