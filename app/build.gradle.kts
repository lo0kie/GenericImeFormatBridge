plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.serialization")
}

import java.util.Properties

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun releaseProperty(name: String): String? =
    (findProperty(name) as String?) ?: System.getenv(name) ?: localProperties.getProperty(name)

val releaseStorePath = releaseProperty("GENERICIME_KEYSTORE")
val releaseRequested = gradle.startParameter.taskNames.any {
    it.contains("release", ignoreCase = true)
}
if (releaseRequested) {
    val required = listOf(
        "GENERICIME_KEYSTORE",
        "GENERICIME_KEYSTORE_PASSWORD",
        "GENERICIME_KEY_ALIAS",
        "GENERICIME_KEY_PASSWORD",
    )
    val missing = required.filter { releaseProperty(it).isNullOrBlank() }
    if (missing.isNotEmpty()) {
        throw GradleException("Release signing requires local.properties or env: ${missing.joinToString()}")
    }
}

android {
    namespace = "com.lookie.genericime"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "io.github.lo0kie.genericime"
        minSdk = 33
        targetSdk = 37
        versionCode = 4
        versionName = "1.0.1"
        ndkVersion = "28.2.13676358"
        ndk { abiFilters += "arm64-v8a" }
        buildConfigField("boolean", "KEEP_IMPORTANT_LOGS", "true")
    }

    buildFeatures {
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        create("release") {
            val ks = releaseStorePath
            if (ks != null) {
                storeFile = file(ks)
                storePassword = releaseProperty("GENERICIME_KEYSTORE_PASSWORD")
                keyAlias = releaseProperty("GENERICIME_KEY_ALIAS")
                keyPassword = releaseProperty("GENERICIME_KEY_PASSWORD")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }
    buildTypes {
        debug { versionNameSuffix = "-debug" }
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    packaging {
        dex { useLegacyPackaging = true }
        jniLibs { useLegacyPackaging = true }
        resources { excludes += setOf("META-INF/*.version") }
    }

    sourceSets {
        getByName("debug").assets.srcDir(
            File(layout.buildDirectory.get().asFile, "generated/genericime-assets/debug")
        )
        getByName("release").assets.srcDir(
            File(layout.buildDirectory.get().asFile, "generated/genericime-assets/release")
        )
    }

    lint { disable += setOf("ChromeOsAbiSupport", "MissingApplicationIcon", "PropertyEscape") }

}

listOf("debug", "release").forEach { variant ->
    val suffix = variant.replaceFirstChar { it.uppercase() }
    val taskName = "prepare${suffix}GenericImeNativeAsset"
    tasks.register(taskName) {
        description = "Copy the stripped native library into the module assets"
        dependsOn("strip${suffix}DebugSymbols")
        val source = layout.buildDirectory.file(
            "intermediates/stripped_native_libs/${variant}/strip${suffix}DebugSymbols/out/lib/arm64-v8a/libgenericime_native.so"
        )
        val target = layout.buildDirectory.file("generated/genericime-assets/${variant}/genericime_native.so")
        inputs.file(source)
        outputs.file(target)
        doLast {
            val src = source.get().asFile
            if (!src.exists()) {
                throw GradleException("Missing stripped native library: ${src.absolutePath}")
            }
            val dst = target.get().asFile
            dst.parentFile.mkdirs()
            src.copyTo(dst, overwrite = true)
        }
    }
    tasks.matching { it.name == "merge${suffix}Assets" }.configureEach {
        dependsOn(taskName)
    }
    tasks.matching {
        it.name == "generate${suffix}LintVitalReportModel" ||
            it.name == "generate${suffix}LintVitalModel" ||
            it.name == "generate${suffix}LintReportModel" ||
            it.name == "generate${suffix}LintModel" ||
            it.name == "lintVitalAnalyze${suffix}" ||
            it.name == "lintAnalyze${suffix}" ||
            it.name == "lint${suffix}"
    }.configureEach {
        dependsOn(taskName)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        allWarningsAsErrors = true
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    testImplementation("junit:junit:4.13.2")
}
