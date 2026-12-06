import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

// Outillage de build (AGP, lint, CycloneDX) : ces bibliothèques transitives ne sont pas
// livrées dans l'APK, mais leurs CVE remontent dans les alertes Dependabot. Dependabot ne
// sait pas mettre à jour une dépendance transitive de plugin : on force ici les versions
// corrigées (à retirer quand les plugins les embarqueront d'eux-mêmes).
buildscript {
    dependencies {
        constraints {
            listOf(
                "org.bouncycastle:bcprov-jdk18on:1.87",
                "org.bouncycastle:bcpkix-jdk18on:1.87",
                "org.bouncycastle:bcutil-jdk18on:1.87",
                "com.google.guava:guava:33.8.0-jre",
                "com.fasterxml.jackson.core:jackson-core:2.23.0",
                "com.fasterxml.jackson.core:jackson-databind:2.23.0",
                "org.bitbucket.b_c:jose4j:0.9.7",
                "org.jdom:jdom2:2.0.6.1",
                "org.apache.commons:commons-lang3:3.22.0",
            ).forEach { coordinates ->
                classpath(coordinates) { because("correctif de sécurité (outillage de build)") }
            }
        }
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.cyclonedx)
    alias(libs.plugins.kover)
}

// Couverture de code (Kover) : rapport agrégé de tous les modules, calculé localement en CI
// (aucun service externe). `./gradlew koverXmlReport koverHtmlReport`.
subprojects {
    apply(plugin = "org.jetbrains.kotlinx.kover")
}

dependencies {
    listOf(
        ":app", ":core:model", ":feature:cast",
        ":protocol:kodi", ":protocol:mediaserver", ":protocol:plex", ":protocol:upnp",
        ":protocol:roku", ":protocol:airplay", ":protocol:firetv",
    ).forEach { kover(project(it)) }
}

// Vérification (non branchée sur `check`) : `./gradlew koverVerify` échoue si la couverture
// globale en lignes passe sous le seuil (ajusté à la fusion, quelques points sous la valeur réelle).
kover {
    reports {
        filters {
            excludes {
                // Code généré, sans logique écrite à la main.
                classes(
                    "*.BuildConfig", "*.R", "*.R\$*", "*.ComposableSingletons*",
                    "*\$\$serializer", "*.Companion\$serializer",
                    // Routes de navigation @Serializable (constructeur et compagnon générés).
                    "io.github.ttbox.kodifin.ui.*Route", "io.github.ttbox.kodifin.ui.*Route\$Companion",
                )
                annotatedBy("androidx.compose.ui.tooling.preview.Preview")

                // UI Compose pure : les fonctions @Composable (et leurs lambdas compilées en classes)
                // sont exclues, mais pas les fichiers *ScreenKt entiers : leur logique non composable
                // (devicesUiState, buildDevice…) reste mesurée. Navigation et thème : sans logique.
                annotatedBy("androidx.compose.runtime.Composable")
                classes("io.github.ttbox.kodifin.ui.NavigationKt*", "io.github.ttbox.kodifin.ui.theme.ThemeKt")

                // Câblage Android / SDK sans logique propre, non testable unitairement.
                classes(
                    "io.github.ttbox.kodifin.MainActivity*",
                    "io.github.ttbox.kodifin.KodifinApp",
                    "io.github.ttbox.kodifin.KodifinAppKt",
                    "io.github.ttbox.kodifin.AppContainer*",
                    // Google Cast : options du SDK, castContext/castDevices, adaptateurs SDK.
                    "io.github.ttbox.kodifin.cast.CastOptionsProvider",
                    "io.github.ttbox.kodifin.cast.CastSdkKt*",
                    "io.github.ttbox.kodifin.cast.SdkCast*",
                    // Stubs no-op datatransport : API du SDK Cast, sans logique à mesurer.
                    "com.google.android.datatransport.*",
                    "com.google.android.datatransport.runtime.*",
                    "com.google.android.datatransport.cct.*",
                    // Découverte : adaptateurs NsdManager / MulticastLock et fabrique des sources réelles.
                    "io.github.ttbox.kodifin.discovery.AndroidNsdBackend*",
                    "io.github.ttbox.kodifin.discovery.AndroidMulticastLock",
                    "io.github.ttbox.kodifin.discovery.AndroidDiscoveryKt",
                    // Rappel réseau de ConnectivityManager (réseau réel).
                    "io.github.ttbox.kodifin.connection.AndroidNetworkChanges*",
                    // Découverte ADB (NsdManager réel : résolution bornée, arrêt Android 14+).
                    "io.github.ttbox.kodifin.ui.adb.AdbServiceDiscovery*",
                    // Partage de fichiers : ContentResolver, ConnectivityManager et service au premier plan
                    // (la logique, SharedFiles et LocalShareKt, reste mesurée).
                    "io.github.ttbox.kodifin.data.AndroidLocalShare",
                    "io.github.ttbox.kodifin.data.AndroidShareBackend*",
                    "io.github.ttbox.kodifin.data.LocalShareService*",
                    // Chiffrement par l'Android Keystore (la logique des secrets, DeviceSecrets, reste mesurée).
                    "io.github.ttbox.kodifin.data.KeystoreSecretStore",
                    // Contrôleurs exigeant Android (clés ADB dans le stockage privé, SDK Cast).
                    "io.github.ttbox.kodifin.controller.AndroidPlatformControllers",
                    "io.github.ttbox.kodifin.controller.AndroidPlatformControllersKt",
                    // Lien ADB réel (dadb, connexion TCP) ; DadbShell lui-même reste mesuré.
                    "io.github.ttbox.kodifin.firetv.DadbShell\$Companion\$dadbLink\$1",
                    // Profil Bluetooth HID Device d'Android (pile Bluetooth réelle).
                    "io.github.ttbox.kodifin.bluetooth.AndroidHidKeyboard*",
                    "io.github.ttbox.kodifin.voice.AndroidSpeechRecognizer*",
                    // Scanner de QR code : aperçu et analyseur CameraX (caméra réelle). Le décodage
                    // (QrFrameDecoder) reste mesuré.
                    "io.github.ttbox.kodifin.ui.transfer.QrCameraScannerKt*",
                    "io.github.ttbox.kodifin.ui.transfer.QrCameraAnalyzer*",
                    // AppFunctions : service (traduction vers l'API du système), son code généré
                    // par KSP et l'adaptateur AppFunctionManager. La logique (AssistantCommands,
                    // AssistantGate) reste mesurée.
                    // Widgets : rendu Glance (widgets et leurs récepteurs), actions Glance, activités
                    // de choix et de relais (câblage Android), liste exacte. La logique
                    // (WidgetCommands, WidgetUiModel et WidgetAction, labelRes, DataStoreWidgetStore,
                    // WidgetLaunchTokens) reste mesurée.
                    "io.github.ttbox.kodifin.widget.NowPlayingWidget*",
                    "io.github.ttbox.kodifin.widget.DeviceShortcutWidget*",
                    "io.github.ttbox.kodifin.widget.DpadWidget*",
                    "io.github.ttbox.kodifin.widget.KodifinWidgetReceiver*",
                    "io.github.ttbox.kodifin.widget.WidgetAndroidKt*",
                    "io.github.ttbox.kodifin.widget.WidgetUiKt*",
                    "io.github.ttbox.kodifin.widget.GlanceWidgetUpdater*",
                    "io.github.ttbox.kodifin.widget.WidgetRefreshReceiver*",
                    "io.github.ttbox.kodifin.widget.PlayPauseAction*",
                    "io.github.ttbox.kodifin.widget.NextAction*",
                    "io.github.ttbox.kodifin.widget.PreviousAction*",
                    "io.github.ttbox.kodifin.widget.VolumeUpAction*",
                    "io.github.ttbox.kodifin.widget.VolumeDownAction*",
                    "io.github.ttbox.kodifin.widget.RefreshAction*",
                    "io.github.ttbox.kodifin.widget.KeyAction*",
                    "io.github.ttbox.kodifin.widget.WakeAction*",
                    "io.github.ttbox.kodifin.widget.WidgetActionCallback*",
                    "io.github.ttbox.kodifin.widget.PlaybackActionCallback*",
                    "io.github.ttbox.kodifin.widget.WidgetConfigActivity*",
                    "io.github.ttbox.kodifin.widget.WidgetLaunchActivity*",
                    "io.github.ttbox.kodifin.assistant.BaseKodifinAppFunctionService*",
                    "io.github.ttbox.kodifin.assistant.KodifinAppFunctionService*",
                    "io.github.ttbox.kodifin.assistant.\$*",
                    "io.github.ttbox.kodifin.assistant.RemoteDevice*",
                    "io.github.ttbox.kodifin.assistant.NowPlaying*",
                    "io.github.ttbox.kodifin.assistant.AndroidAppFunctionsToggle*",
                    "appfunctions_aggregated_deps.*",
                    // Résolution des textes via les Resources Android (UiText lui-même reste mesuré).
                    "io.github.ttbox.kodifin.text.AndroidTextResources",
                    "io.github.ttbox.kodifin.text.AndroidTextResourcesKt",
                    "io.github.ttbox.kodifin.ui.text.UiTextAndroidKt",
                )
            }
        }
        verify {
            rule("Couverture globale (lignes)") {
                minBound(80)
            }
        }
        total {
            verify {
                onCheck.set(false)
            }
        }
    }
}

// Inventaire CycloneDX (scan CVE) : uniquement les bibliothèques réellement embarquées
// dans l'application, pas l'outillage de build (lint, compilateur, plugins).
allprojects {
    tasks.withType<org.cyclonedx.gradle.CyclonedxDirectTask>().configureEach {
        includeConfigs.set(listOf("runtimeClasspath", "releaseRuntimeClasspath"))
        includeBuildEnvironment.set(false)
    }
}

// Code mort : les diagnostics d'inutilisé du compilateur font échouer la compilation (tous
// modules, sources de test comprises). Le reste est couvert par scripts/check-dead-code.sh
// (imports, déclarations privées / internal) et le lint UnusedResources de :app.
val deadCodeDiagnostics =
    listOf(
        "UNUSED_VARIABLE", "UNUSED_ANONYMOUS_PARAMETER", "UNUSED_EXPRESSION", "UNUSED_LAMBDA_EXPRESSION",
        "VARIABLE_NEVER_READ", "ASSIGNED_VALUE_IS_NEVER_READ", "VARIABLE_INITIALIZER_IS_REDUNDANT",
    )
subprojects {
    tasks.withType<KotlinCompilationTask<*>>().configureEach {
        compilerOptions {
            // -Wextra : sans lui, le compilateur K2 n'exécute pas les vérifications d'inutilisé.
            extraWarnings.set(true)
            freeCompilerArgs.addAll(deadCodeDiagnostics.map { "-Xwarning-level=$it:error" })
            freeCompilerArgs.add("-Xrender-internal-diagnostic-names")
        }
    }
}

// Sans traceur : le SDK Cast tire le transport de télémétrie Google (datatransport, encodeurs
// Firebase). Exclu de tous les modules Android ; les stubs no-op de :feature:cast
// (src/main/java/com/google/android/datatransport) satisfont ses références, tests compris.
subprojects {
    listOf("com.android.application", "com.android.library").forEach { pluginId ->
        plugins.withId(pluginId) {
            configurations.configureEach {
                exclude(group = "com.google.android.datatransport")
                exclude(group = "com.google.firebase", module = "firebase-encoders")
                exclude(group = "com.google.firebase", module = "firebase-encoders-json")
                exclude(group = "com.google.firebase", module = "firebase-encoders-proto")
            }
        }
    }
}

// Modules protocole : bibliothèques Kotlin/JVM pures, testables sans Android.
subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
        extensions.configure<KotlinJvmProjectExtension> {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_17)
                allWarningsAsErrors.set(false)
            }
        }
        tasks.withType<Test>().configureEach {
            testLogging {
                events("failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }
}
