plugins {
    alias(libs.plugins.kotlin.jvm)
    // Code exécuté sur Android : lint (NewApi notamment) l'analyse avec le minSdk de :app (checkDependencies).
    id("com.android.lint")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":core:model"))
    testImplementation(libs.junit)
    testImplementation(testFixtures(project(":core:model")))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.turbine)
}
