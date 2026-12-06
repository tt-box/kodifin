plugins {
    alias(libs.plugins.kotlin.jvm)
    // Code exécuté sur Android : lint (NewApi notamment) l'analyse avec le minSdk de :app (checkDependencies).
    id("com.android.lint")
}

dependencies {
    api(project(":core:model"))
    implementation(libs.dadb)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // Contrat des capacités (assertHonorsCapabilities) partagé par les modules.
    testImplementation(testFixtures(project(":core:model")))
}
