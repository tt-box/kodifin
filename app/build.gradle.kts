import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    // Génération du service AppFunctions (pilotage par l'assistant du système).
    alias(libs.plugins.ksp)
}

// Identifiants de signature, hors du dépôt : `keystore.properties` à la racine en local
// (ignoré par git), variables d'environnement KODIFIN_* en CI. Sans eux, la config release
// est absente et assembleRelease produit un APK non signé (suffisant pour vérifier R8).
val keystoreProperties =
    Properties().apply {
        val file = rootProject.file("keystore.properties")
        if (file.exists()) file.inputStream().use { load(it) }
    }

fun signingValue(key: String, environmentVariable: String): String? =
    keystoreProperties.getProperty(key) ?: System.getenv(environmentVariable)

val releaseStoreFile = signingValue("storeFile", "KODIFIN_STORE_FILE")
val releaseStorePassword = signingValue("storePassword", "KODIFIN_STORE_PASSWORD")
val releaseKeyAlias = signingValue("keyAlias", "KODIFIN_KEY_ALIAS")
val releaseKeyPassword = signingValue("keyPassword", "KODIFIN_KEY_PASSWORD")
val hasReleaseSigning =
    listOf(releaseStoreFile, releaseStorePassword, releaseKeyAlias, releaseKeyPassword)
        .all { !it.isNullOrBlank() }

android {
    namespace = "io.github.ttbox.kodifin"
    // Compilation contre le SDK 37.2 (exigé par Compose 1.13, okhttp-android et mediarouter) ;
    // la cible reste Android 16.
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "io.github.ttbox.kodifin"
        minSdk = 26
        targetSdk = 36
        // Valeurs par défaut ; le workflow de release les surcharge pour la seule variante
        // release (androidComponents ci-dessous).
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                // Clé d'envoi RSA 4096 (alias kodifin-upload). minSdk 26 : v1 (JAR) inutile, v2 couvre Android 7+,
                // v3 / v3.1 permettent une future rotation de clé (Android 9+ / 13+).
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    // Langue par application (Android 13+) : la liste des langues est déduite des dossiers values-*.
    // La langue par défaut (values/) est le français, déclarée dans res/resources.properties.
    androidResources {
        generateLocaleConfig = true
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkDependencies = true
        // Sources de test non analysées : supprime les tâches lintAnalyze*UnitTest/AndroidTest
        // (30 à 60 s en CI quand le cache est invalidé) ; les tests ne sont pas livrés.
        ignoreTestSources = true
        // Les mises à jour de dépendances sont gérées par Dependabot.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
        // Cible Android 16 (API 36) volontaire.
        disable += "OldTargetApi"
        // Code mort : ressources et identifiants jamais référencés (:feature:cast compris).
        error += setOf("UnusedResources", "UnusedIds")
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

// Version issue du tag git (KODIFIN_VERSION_*), appliquée à la seule variante release : les
// tâches debug (tests, lint) gardent les mêmes entrées qu'en CI et restent reprises du cache
// quand la release les lance dans le même appel Gradle.
androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        val code = System.getenv("KODIFIN_VERSION_CODE")?.toIntOrNull()
        val name = System.getenv("KODIFIN_VERSION_NAME")
        variant.outputs.forEach { output ->
            code?.let { output.versionCode.set(it) }
            name?.let { output.versionName.set(it) }
        }
    }
}

// Schéma AppFunctions généré par KSP pour la variante testée (testDebugUnitTest → debug) : AssistantGateTest le compare à FUNCTION_IDS.
tasks.withType<Test>().configureEach {
    val variant = name.removePrefix("test").removeSuffix("UnitTest").replaceFirstChar { it.lowercase() }
    systemProperty(
        "kodifin.appFunctionSchema",
        layout.buildDirectory.file("generated/ksp/$variant/resources/assets/kodifin_app_function_service.xml").get().asFile.absolutePath,
    )
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":protocol:kodi"))
    implementation(project(":protocol:mediaserver"))
    implementation(project(":protocol:plex"))
    implementation(project(":protocol:upnp"))
    implementation(project(":protocol:roku"))
    implementation(project(":protocol:airplay"))
    implementation(project(":protocol:firetv"))
    implementation(project(":feature:cast"))

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    // QR code (export/import d'appareils) : ZXing core (Apache 2.0, pur Java) génère et décode,
    // CameraX (AndroidX) fournit l'aperçu et les images analysées. Ni ML Kit ni Play Services,
    // aucune télémétrie, aucune image conservée ni transmise.
    implementation(libs.zxing.core)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    // AppFunctions : API du système (Android 16+) par laquelle un assistant autorisé (Gemini)
    // appelle des fonctions de l'application, sur l'appareil. Aucun envoi de données par la
    // bibliothèque ; désactivées tant que l'utilisateur ne l'a pas autorisé dans les réglages.
    implementation(libs.androidx.appfunctions)
    ksp(libs.androidx.appfunctions.compiler)
    constraints {
        // AppFunctions tire guava 32.0.1-android, livré dans l'APK et vulnérable
        // (désérialisation : allocation mémoire non bornée, corrigée en 33.7.2) : version corrigée imposée.
        implementation(libs.guava) { because("correctif de sécurité (guava ≤ 33.7.1)") }
        // Glance 1.2.0 tire WorkManager 2.7.1 et Room 2.2.5, dont les règles R8 laissent supprimer
        // des constructeurs appelés par réflexion : plantage de la version optimisée au démarrage.
        implementation(libs.androidx.work.runtime) { because("règles R8 de WorkManager 2.7.1 et Room 2.2.5 incomplètes") }
    }
    // Widgets d'écran d'accueil (Glance, Apache 2.0) : rendu en RemoteViews, aucun envoi de données.
    implementation(libs.androidx.glance.appwidget)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    // Contrat des capacités (assertHonorsCapabilities) partagé par les modules.
    testImplementation(testFixtures(project(":core:model")))
}
