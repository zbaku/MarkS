import com.android.build.api.variant.HasUnitTestBuilder
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val releaseStoreFilePath = (findProperty("MARKS_RELEASE_STORE_FILE") as String?)
    ?: System.getenv("MARKS_RELEASE_STORE_FILE")
val releaseStorePassword = (findProperty("MARKS_RELEASE_STORE_PASSWORD") as String?)
    ?: System.getenv("MARKS_RELEASE_STORE_PASSWORD")
val releaseKeyAlias = (findProperty("MARKS_RELEASE_KEY_ALIAS") as String?)
    ?: System.getenv("MARKS_RELEASE_KEY_ALIAS")
val releaseKeyPassword = (findProperty("MARKS_RELEASE_KEY_PASSWORD") as String?)
    ?: System.getenv("MARKS_RELEASE_KEY_PASSWORD")
val releaseStoreFile = releaseStoreFilePath?.takeIf { it.isNotBlank() }?.let { file(it) }?.takeIf { it.isFile }
val hasReleaseSigning = releaseStoreFile != null &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "com.marks.terminal"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.marks.terminal"
        minSdk = 31
        targetSdk = 36
        versionCode = 3
        versionName = "2.0.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                cFlags += listOf("-Wall", "-Wextra", "-O2")
                cppFlags += "-std=c++17"
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
                )
            }
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            // CMake 4.1.2 from SDK repo is x86_64-only; use native arm64 CMake via cmake.dir=/usr
        }
    }

    androidResources {
        noCompress += listOf("gz", "tgz", "so")
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.kotlin_module",
                "META-INF/versions/9/previous-compilation-data.bin"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = false
        unitTests.isIncludeAndroidResources = true
    }
}

val expectedRootfsSha256 = "2d78e47e4ecfb35ed62afee7c13ebc4e69c7a0fa19b96710c08ad1e7720de89e"
val verifyRootfsAssetSha256 = tasks.register("verifyRootfsAssetSha256") {
    val assetFile = layout.projectDirectory.file("src/main/assets/ubuntu-26.04-lts-full-arm64.tar.gz").asFile
    val stampFile = layout.buildDirectory.file("intermediates/rootfs-sha256.verified").get().asFile
    inputs.file(assetFile)
    outputs.file(stampFile)
    doLast {
        if (!assetFile.isFile) {
            throw GradleException(
                "Missing rootfs asset: ${assetFile.absolutePath}. " +
                    "Fetch Ubuntu 26.04 LTS resolute arm64 rootfs.tar.xz from LinuxContainers and convert via xz -dc | gzip -9 (expected SHA-256: $expectedRootfsSha256)."
            )
        }
        val md = MessageDigest.getInstance("SHA-256")
        assetFile.inputStream().use { inp ->
            val buf = ByteArray(65536)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        val actual = md.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expectedRootfsSha256, ignoreCase = true)) {
            throw GradleException("Rootfs asset SHA-256 mismatch: expected=$expectedRootfsSha256 actual=$actual")
        }
        stampFile.parentFile.mkdirs()
        stampFile.writeText("$actual\n")
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(verifyRootfsAssetSha256)
}

// Compose Preview (AGP 9.5) needs a unit-test component for every variant
// to package Android XML resources/themes into the resource APK for Layoutlib.
// Release variants have unit tests disabled by default, so enable them all.
androidComponents {
    beforeVariants(selector().all()) { variant ->
        (variant as HasUnitTestBuilder).enableUnitTest = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18")
    testImplementation("androidx.test:core:1.7.0")
}
