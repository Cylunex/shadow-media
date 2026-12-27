import com.android.build.api.variant.HostTestBuilder

plugins {
    alias(libs.plugins.android.library)
}
android {
    namespace = "com.shadow.media.library"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests.getValue(HostTestBuilder.UNIT_TEST_TYPE).enable = true
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    api(project(":core:model"))
    api(project(":core:database"))
    implementation(project(":core:network"))
    implementation(project(":core:provider"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.androidx.core.ktx)
    implementation(libs.appauth)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.documentfile)
    implementation(libs.jsoup)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.json)
    testImplementation(libs.mockwebserver)
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    inputs.property("novelValidationUrl", providers.environmentVariable("NOVEL_VALIDATION_URL").orElse(""))
}
