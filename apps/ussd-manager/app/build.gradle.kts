plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ktlint)
}

// SHA-256 of the release signing certificate, lowercase hex without separators. The app refuses to run
// when the installed APK is signed by anything else. Supplied at release build time; never committed.
val expectedSigningCertSha256: String =
    providers.gradleProperty("ussdManager.signingCertSha256").orElse("").get()

// The device API: base URL, SHA-256 SPKI pins of the backend's TLS keys (comma-separated, at least two), and the
// backend's command-signing public key (base64 SPKI). No defaults: without them the app talks to nothing and
// executes nothing.
val deviceApiBaseUrl: String = providers.gradleProperty("ussdManager.apiBaseUrl").orElse("").get()
val deviceApiPins: String = providers.gradleProperty("ussdManager.apiPins").orElse("").get()
val commandPublicKey: String = providers.gradleProperty("ussdManager.commandPublicKey").orElse("").get()

android {
    namespace = "et.escrow.ussdmanager"
    // Compose 1.13 (BOM 2026.11) needs API 37.1 to compile against.
    compileSdk {
        version =
            release(37) {
                minorApiLevel = 1
            }
    }

    defaultConfig {
        applicationId = "et.escrow.ussdmanager"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "EXPECTED_SIGNING_CERT_SHA256", "\"$expectedSigningCertSha256\"")
        buildConfigField("String", "DEVICE_API_BASE_URL", "\"$deviceApiBaseUrl\"")
        buildConfigField("String", "DEVICE_API_PINS", "\"$deviceApiPins\"")
        buildConfigField("String", "COMMAND_PUBLIC_KEY", "\"$commandPublicKey\"")
        buildConfigField("boolean", "ADB_TEST_BUILD", "false")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // The release build for testing on a phone over USB: identical to release except that USB debugging does not
        // fail the gate and failed checks are shown. Its own application id keeps it apart from the real app, and the
        // backend's attestation policy pins the real id, so this build can never enrol in production.
        create("adbTest") {
            initWith(getByName("release"))
            applicationIdSuffix = ".adbtest"
            versionNameSuffix = "-adbtest"
            matchingFallbacks += "release"
            buildConfigField("boolean", "ADB_TEST_BUILD", "true")
        }
    }

    // The adbTest build carries the menu script source for its USSD dry-run receiver. Release builds get scripts only
    // signed, from the backend.
    sourceSets.getByName("adbTest").assets.directories += rootProject.file("menu-scripts").path

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.all {
            // The SMS parser is tested against the shared, redacted fixtures (fixtures/telebirr-sms).
            val fixtures = rootProject.file("../../fixtures/telebirr-sms/fixtures.json")
            it.inputs.file(fixtures)
            it.systemProperty("telebirr.fixtures", fixtures.absolutePath)
            // Menu scripts are tested against the screens recorded from the real *127# menu.
            val menuScripts = rootProject.file("menu-scripts")
            it.inputs.dir(menuScripts)
            it.systemProperty("menu.scripts", menuScripts.absolutePath)
            // Request signing is tested against the vectors the backend is tested with too (fixtures/device-api).
            val canonical = rootProject.file("../../fixtures/device-api/canonical-requests.json")
            it.inputs.file(canonical)
            it.systemProperty("device.canonical", canonical.absolutePath)
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        // Version-freshness checks are handled by Dependabot, not by failing the build.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)

    implementation(libs.okhttp)

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)
    // Android ships org.json in the framework; local unit tests need a real implementation of the same API.
    testImplementation(libs.org.json)
}
