import com.android.build.api.variant.HostTestBuilder
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.shadow.media"
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        applicationId = "com.shadow.media"
        minSdk = 26
        targetSdk = 37
        versionCode = 54
        versionName = "1.1.35"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions { unitTests.isIncludeAndroidResources = true }

    buildTypes {
        debug { isMinifyEnabled = false }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        create("benchmark") {
            initWith(getByName("release"))
            applicationIdSuffix = ".benchmark"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }
    sourceSets.getByName("benchmark").assets.directories.add(rootProject.file("fixtures/reading").path)

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:provider"))
    implementation(project(":core:database"))
    implementation(project(":core:network"))
    implementation(project(":core:playback"))
    implementation(project(":core:library"))
    implementation(project(":experience:audio"))
    implementation(project(":experience:reading"))
    coreLibraryDesugaring(libs.desugar.jdk)

    implementation(libs.androidx.core.ktx)
    implementation(libs.timber)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.media3.ui.compose.material3)
    implementation(libs.media3.ui)
    implementation(libs.paging.compose)
    implementation(libs.androidx.profileinstaller)

    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    implementation(libs.androidx.work.runtime.ktx)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

// The combined MDC/Novel check reads unit test reports for all three app variants.
androidComponents {
    beforeVariants { variant ->
        if (variant.buildType == "release" || variant.buildType == "benchmark") {
            variant.hostTests.getValue(HostTestBuilder.UNIT_TEST_TYPE).enable = true
        }
    }
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    maxHeapSize = "1024m"
    jvmArgs("-XX:+ExitOnOutOfMemoryError")
    inputs.property("mdcValidationReceipt", providers.environmentVariable("MDC_VALIDATION_RECEIPT").orElse(""))
    inputs.property("mdcValidationUrl", providers.environmentVariable("MDC_VALIDATION_URL").orElse(""))
    inputs.property("mdcAssociationConfig", providers.environmentVariable("MDC_ASSOCIATION_CONFIG").orElse(""))
    outputs.upToDateWhen { System.getenv("MDC_ASSOCIATION_CONFIG").isNullOrEmpty() }
    inputs.property("nativeReaderScreenshots", providers.environmentVariable("NATIVE_READER_SCREENSHOTS").orElse(""))
}

// Resolves artifacts only. This task does not compile, package, sign or install an APK.
tasks.register("writeRuntimeInventory") {
    val output = layout.buildDirectory.file("reports/runtime-artifacts.tsv")
    outputs.file(output)
    outputs.upToDateWhen { false } // Resolve the current graph even if a prior inventory exists.
    doLast {
        val rows = listOf("releaseRuntimeClasspath", "coreLibraryDesugaring").flatMap { configuration -> configurations.getByName(configuration).incoming.artifactView {
            componentFilter { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier }
        }.artifacts.artifacts }.distinctBy { it.id }
            .map { artifact ->
                val id = artifact.id.componentIdentifier as org.gradle.api.artifacts.component.ModuleComponentIdentifier
                "${id.group}:${id.module}:${id.version}\t${artifact.file.absolutePath}"
            }.sorted()
        output.get().asFile.apply { parentFile.mkdirs(); writeText(rows.joinToString("\n", postfix = "\n")) }
    }
}
