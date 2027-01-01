import org.gradle.api.GradleException
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URI

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "labs.sypher.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "labs.sypher.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "0.5.0"

        val configuredCloudUrl = (
            (project.findProperty("SYPHER_CLOUD_BASE_URL") as String?)
                ?: System.getenv("SYPHER_CLOUD_BASE_URL")
                ?: ""
            )
            .trim()
            .trimEnd('/')
        if (configuredCloudUrl.isNotEmpty()) {
            val parsedUri = runCatching { URI(configuredCloudUrl) }.getOrNull()
                ?: throw GradleException("Invalid SYPHER_CLOUD_BASE_URL.")
            val scheme = parsedUri.scheme?.lowercase()
            val host = parsedUri.host?.lowercase()
            if (configuredCloudUrl.any { it.isWhitespace() } ||
                host.isNullOrBlank() ||
                parsedUri.userInfo != null ||
                parsedUri.query != null ||
                parsedUri.fragment != null
            ) {
                throw GradleException(
                    "SYPHER_CLOUD_BASE_URL must be a clean base URL without credentials, query, fragment, or whitespace.",
                )
            }
            val isLoopback = host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2"
            val isReleaseTask = gradle.startParameter.taskNames.any {
                it.contains("Release", ignoreCase = true)
            }
            if (scheme != "https" && !(scheme == "http" && isLoopback && !isReleaseTask)) {
                throw GradleException(
                    if (isReleaseTask) {
                        "Release builds require an https:// SYPHER_CLOUD_BASE_URL."
                    } else {
                        "SYPHER_CLOUD_BASE_URL must use https:// (or http:// only for localhost/127.0.0.1/10.0.2.2 in non-release builds)."
                    },
                )
            }
        }
        val escapedCloudUrl = configuredCloudUrl
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        buildConfigField("String", "SYPHER_CLOUD_BASE_URL", "\"$escapedCloudUrl\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if ((project.findProperty("sypher.litertlm.smoke.required") as String?)?.equals("true", ignoreCase = true) == true) {
            testInstrumentationRunnerArguments["sypher_litertlm_smoke_required"] = "true"
        }
    }

    val releaseKeystorePath = (
        (project.findProperty("SYPHER_RELEASE_KEYSTORE_PATH") as String?)
            ?: System.getenv("SYPHER_RELEASE_KEYSTORE_PATH")
            ?: ""
        ).trim()
    val releaseKeystorePassword = (
        (project.findProperty("SYPHER_RELEASE_KEYSTORE_PASSWORD") as String?)
            ?: System.getenv("SYPHER_RELEASE_KEYSTORE_PASSWORD")
            ?: ""
        )
    val releaseKeyAlias = (
        (project.findProperty("SYPHER_RELEASE_KEY_ALIAS") as String?)
            ?: System.getenv("SYPHER_RELEASE_KEY_ALIAS")
            ?: ""
        ).trim()
    val releaseKeyPassword = (
        (project.findProperty("SYPHER_RELEASE_KEY_PASSWORD") as String?)
            ?: System.getenv("SYPHER_RELEASE_KEY_PASSWORD")
            ?: ""
        )
    val hasReleaseSigning = releaseKeystorePath.isNotEmpty() &&
        releaseKeystorePassword.isNotEmpty() &&
        releaseKeyAlias.isNotEmpty() &&
        releaseKeyPassword.isNotEmpty()

    if (hasReleaseSigning) {
        val ksFile = file(releaseKeystorePath)
        if (!ksFile.isFile) {
            throw GradleException("SYPHER_RELEASE_KEYSTORE_PATH does not point to an existing file.")
        }
        signingConfigs {
            create("release") {
                storeFile = ksFile
                storePassword = releaseKeystorePassword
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
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        noCompress += listOf("litertlm", "tflite")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            pickFirsts += "**/liblitertlm_jni.so"
        }
    }

    lint {
        abortOnError = true
        disable += setOf(
            "GradleDependency",
            "AndroidGradlePluginVersion",
            "NewerVersionAvailable",
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

val robolectricSdk35 by configurations.creating {
    isTransitive = false
}

val robolectricSdkDir = layout.buildDirectory.dir("robolectric-sdks")

val syncRobolectricSdks by tasks.registering(Sync::class) {
    from(robolectricSdk35)
    into(robolectricSdkDir)
}

tasks.withType<Test>().configureEach {
    dependsOn(syncRobolectricSdks)
    System.getProperty("sypher.litertlm.smoke.required")?.let {
        systemProperty("sypher.litertlm.smoke.required", it)
    }
    System.getProperty("sypher.litertlm.smoke.model")?.let {
        systemProperty("sypher.litertlm.smoke.model", it)
    }
    val sdkDirProvider = robolectricSdkDir
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-Drobolectric.offline=true",
                "-Drobolectric.dependency.dir=${sdkDirProvider.get().asFile.absolutePath}",
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "--add-opens=java.base/java.util=ALL-UNNAMED",
                "--add-opens=java.base/java.io=ALL-UNNAMED",
                "--add-opens=java.base/java.net=ALL-UNNAMED",
                "--add-opens=java.base/java.security=ALL-UNNAMED",
                "--add-opens=java.base/java.text=ALL-UNNAMED",
                "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
                "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
                "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
            )
        },
    )
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.litertlm.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    testImplementation(libs.junit)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.robolectric)
    testRuntimeOnly(libs.litertlm.jvm)
    add(robolectricSdk35.name, libs.robolectric.android.all.sdk35)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)

    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.kotlinx.coroutines.test)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
