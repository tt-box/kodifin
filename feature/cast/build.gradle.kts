import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "io.github.ttbox.kodifin.cast"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Comme :app (qui l'analyse via checkDependencies) : sources de test non analysées.
    lint {
        ignoreTestSources = true
        error += setOf("UnusedResources", "UnusedIds")
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    api(project(":core:model"))
    api(libs.play.services.cast.framework)
    api(libs.androidx.mediarouter)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // Contrat des capacités (assertHonorsCapabilities) partagé avec les protocoles et l'application.
    testImplementation(testFixtures(project(":core:model")))
    // Lecture du bytecode du SDK Cast et des stubs datatransport (tests de garde uniquement).
    testImplementation(libs.asm)
}
