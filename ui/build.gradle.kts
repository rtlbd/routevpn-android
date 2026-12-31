@file:Suppress("UnstableApiUsage")

import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

val pkg: String = providers.gradleProperty("amneziawgPackageName").get()

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.kapt)
    alias(libs.plugins.kotlin.serialization)
}

android {
    buildFeatures {
        buildConfig = true
        dataBinding = true
        viewBinding = true
    }
    // Source/R/BuildConfig live in org.amnezia.awg; only the installed application id is rebranded.
    namespace = "org.amnezia.awg"
    defaultConfig {
        applicationId = pkg
        targetSdk = 36
        versionCode = providers.gradleProperty("amneziawgVersionCode").get().toInt()
        versionName = providers.gradleProperty("amneziawgVersionName").get()
        buildConfigField("int", "MIN_SDK_VERSION", minSdk.toString())
        // RouteVPN API addresses and their SPKI pins (comma-separated "sha256/..."), from Gradle
        // properties so no environment is hard-coded. Empty: debug builds use the in-app mock API,
        // release builds have no account features. Not secrets: both end up in the APK anyway.
        // Both are checked here so a bad value fails the build instead of every app start.
        buildConfigField("String", "API_BASE_URL", quoted(apiBaseUrl(providers.gradleProperty("routevpnApiBaseUrl").orElse("").get())))
        buildConfigField("String", "API_PINS", quoted(apiPins(providers.gradleProperty("routevpnApiPins").orElse("").get())))
        // True only in the Google Play build: no link that leads to a purchase, updates from Play
        // (org.amnezia.awg.appinfo.GooglePlayRule).
        buildConfigField("boolean", "GOOGLE_PLAY", "false")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles("proguard-android-optimize.txt")
            packaging {
                resources {
                    excludes += "DebugProbesKt.bin"
                    excludes += "kotlin-tooling-metadata.json"
                    excludes += "META-INF/*.version"
                }
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        // The AAB for Google Play (release.yml). Differs from release only by the flag.
        create("googleplay") {
            initWith(getByName("release"))
            buildConfigField("boolean", "GOOGLE_PLAY", "true")
            matchingFallbacks += "release"
        }
    }
    // Release CI passes -PamneziawgSplitAbi=true to get one APK per ABI plus a universal APK.
    // Without the property the build is unchanged (single APK / AAB with all ABIs).
    splits {
        abi {
            isEnable = providers.gradleProperty("amneziawgSplitAbi").isPresent
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            isUniversalApk = true
        }
    }
    androidResources {
        // The app ships English (default, res/resources.properties) and Bengali only; drop library
        // translations for other languages so the UI never mixes languages.
        localeFilters += listOf("en", "bn")
        generateLocaleConfig = true
    }
    lint {
        disable += "LongLogTag"
        warning += "MissingTranslation"
        warning += "ImpliedQuantity"
    }
}

dependencies {
    implementation(project(":tunnel"))
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.coordinatorlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.google.material)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.retrofit)
    implementation(libs.retrofit.converter.kotlinx.serialization)
    coreLibraryDesugaring(libs.desugarJdkLibs)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}

/**
 * `routevpnApiBaseUrl`: empty, or comma-separated https:// URLs (http:// only for localhost, as the
 * app allows) of the same Core, the main one first.
 */
fun apiBaseUrl(value: String): String {
    if (value.isBlank()) return ""
    val local = Regex("^http://(localhost|127\\.0\\.0\\.1)(:[0-9]+)?(/.*)?$")
    val urls = value.split(',').map { it.trim() }
    require(urls.all { Regex("^https://[^/\\s]+(/\\S*)?$").matches(it) || local.matches(it) }) {
        "routevpnApiBaseUrl must be https:// URLs"
    }
    return urls.joinToString(",")
}

/**
 * `routevpnApiPins`: empty, or at least two comma-separated SPKI pins `sha256/<44 Base64 chars>`
 * (primary and backup), the same rules ApiClientFactory enforces at run time.
 */
fun apiPins(value: String): String {
    val pins = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    if (pins.isEmpty()) return ""
    require(pins.size >= 2) { "routevpnApiPins needs at least two pins (primary and backup)" }
    val pin = Regex("^sha256/[A-Za-z0-9+/]{43}=$")
    require(pins.all { pin.matches(it) }) { "routevpnApiPins entries must be sha256/ followed by a Base64 SHA-256 hash" }
    return pins.joinToString(",")
}

fun quoted(value: String): String {
    require(value.none { it == '"' || it == '\\' || it == '\n' }) { "unexpected character in a BuildConfig value" }
    return "\"$value\""
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.add("-Xlint:unchecked")
    options.isDeprecation = true
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
}

// Writes the resolved third-party components that end up in the release app (runtime classpath
// plus the desugared JDK library), one group:module:version per line. Used by the release SBOM
// (scripts/ci/release_tool.py sbom); relies only on Gradle's dependency resolution.
val writeReleaseDependencies by tasks.registering {
    description = "Lists resolved release dependencies for the SBOM."
    val outputFile = layout.buildDirectory.file("sbom/release-dependencies.txt")
    outputs.file(outputFile)
    outputs.upToDateWhen { false }
    doLast {
        val coordinates = listOf("releaseRuntimeClasspath", "coreLibraryDesugaring")
            .flatMap { name -> configurations.getByName(name).incoming.resolutionResult.allComponents }
            .mapNotNull { it.id as? ModuleComponentIdentifier }
            .map { "${it.group}:${it.module}:${it.version}" }
            .distinct()
            .sorted()
        check(coordinates.isNotEmpty()) { "no release dependencies resolved" }
        outputFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(coordinates.joinToString(separator = "\n", postfix = "\n"))
        }
    }
}
