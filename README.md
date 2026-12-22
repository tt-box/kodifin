# Kodifin

[![CI](https://github.com/tt-box/kodifin/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/tt-box/kodifin/actions/workflows/ci.yml)
[![Fusion auto Dependabot](https://github.com/tt-box/kodifin/actions/workflows/dependabot-automerge.yml/badge.svg)](https://github.com/tt-box/kodifin/actions/workflows/dependabot-automerge.yml)
[![Dependabot](https://img.shields.io/badge/Dependabot-activé-025E8C?logo=dependabot&logoColor=white)](https://github.com/tt-box/kodifin/security/dependabot)
[![Scan CVE](.github/badges/cve.svg)](https://github.com/tt-box/kodifin/actions/workflows/ci.yml)
[![Couverture](.github/badges/coverage.svg)](https://github.com/tt-box/kodifin/actions/workflows/ci.yml)
[![Traceurs](https://img.shields.io/badge/traceurs-0-brightgreen)](scripts/check-no-trackers.sh)

[![Android](https://img.shields.io/badge/Android-8%2B%20%E2%86%92%2016%20(API%2036)-3DDC84?logo=android&logoColor=white)](app/build.gradle.kts)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white)](gradle/libs.versions.toml)
[![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?logo=jetpackcompose&logoColor=white)](gradle/libs.versions.toml)
[![AGP](https://img.shields.io/badge/AGP-9.5.3-02303A?logo=gradle&logoColor=white)](gradle/libs.versions.toml)

Télécommande Android pour media centers et lecteurs réseau, **sans aucun traceur**.
Cible Android 16 (API 36), compatible Android 8+.
Interface Material 3 Expressive, avec thème clair, sombre ou aligné sur le système.

Kodifin pilote avec une seule application les appareils d'une maison : Kodi, Jellyfin, Emby,
Plex, les renderers UPnP/DLNA, Chromecast, AirPlay 1, Roku, Fire TV et Android TV. Il les
découvre sur le réseau local, puis offre la même télécommande pour tous : touches de
navigation, lecture, volume, saisie de texte au clavier du téléphone, file d'attente,
bibliothèque, recherche, lecture d'une adresse ou d'un fichier du téléphone, et transfert de
la lecture d'un appareil à un autre. Les fonctions avancées n'apparaissent que si l'appareil
les prend en charge.

L'application ne parle qu'à l'appareil piloté, sans compte ni serveur intermédiaire. Elle est
écrite en Kotlin avec Jetpack Compose (Material 3) ; chaque protocole est une bibliothèque
Kotlin/JVM indépendante, testable sans émulateur.

| Appareil | Protocole | Découverte | Fonctions |
|---|---|---|---|
| Kodi | JSON-RPC 2.0 : HTTP `/jsonrpc` (+ transport WebSocket port 9090) | mDNS `_xbmc-jsonrpc-h._tcp` | navigation, lecture, volume, recherche, lecture d'URL, saisie de texte, état de lecture, bibliothèques (67 méthodes cataloguées) |
| Jellyfin / Emby | REST `/Sessions/…` | UDP 7359 (`who is JellyfinServer?`) | contrôle d'une session cliente, état de lecture |
| Plex | Remote Control du lecteur (port 32500) | GDM 239.0.0.250:32412 | navigation, lecture, volume, recherche ; liaison de compte par code plex.tv/link |
| UPnP / DLNA | AVTransport + RenderingControl (SOAP) | SSDP `MediaRenderer:1` | lecture d'URL, pause, recherche, volume, état |
| Chromecast | SDK Google Cast (récepteur par défaut) | MediaRouter | lecture d'URL, pause, recherche, volume |
| AirPlay | AirPlay 1 vidéo (HTTP port 7000) | mDNS `_airplay._tcp` | lecture d'URL, pause, recherche, arrêt |
| Roku | External Control Protocol (port 8060) | SSDP `roku:ecp` | touches, texte, lecture d'URL (Play on Roku) |
| Fire TV / Android TV | ADB réseau (port 5555, bibliothèque dadb) | mDNS `_amzn-wplay._tcp` | touches, texte, lecture d'URL |

Le code a été écrit à partir des spécifications publiques de chaque protocole.

## Vie privée

- Aucun SDK d'analyse, de publicité ni de rapport de plantage.
- Le transport de télémétrie Google (`com.google.android.datatransport`), embarqué
  par le SDK Cast, est **exclu** du build de tous les modules Android (`build.gradle.kts` racine). Des stubs no-op
  (`feature/cast`) satisfont les références du SDK Cast sans aucun envoi ; des tests vérifient
  à chaque mise à jour que le SDK Cast n'utilise rien d'absent des stubs et que ceux-ci ne
  peuvent rien émettre.
- `scripts/check-no-trackers.sh` fait échouer la CI si une bibliothèque de pistage
  apparaît dans le classpath release ou dans l'APK.
- Seuls échanges hors du réseau local : plex.tv, uniquement si l'utilisateur lie un compte Plex.
- Commande vocale (désactivée par défaut) : reconnaissance **sur l'appareil** (Android 13+,
  pack de langue français hors ligne), via le moteur du système, sans SDK ajouté. Le micro n'est
  ouvert que pendant une écoute lancée par le bouton micro ; aucun audio n'est enregistré, seul
  le texte reconnu sert à piloter l'appareil. Option distincte, désactivée par défaut :
  « Autoriser la reconnaissance en ligne », qui confie l'audio de la commande au service vocal
  du système (par ex. Google) quand la reconnaissance locale est indisponible.
- Pilotage par l'assistant (désactivé par défaut, Android 16+) : via l'API AppFunctions du
  système, l'assistant autorisé par Android (Gemini) peut appeler quelques commandes de Kodifin
  (lecture, volume, touches, lancement d'un titre, transfert), exécutées sur le téléphone vers
  les appareils du réseau local. Les fonctions restent désactivées côté système tant que le
  réglage n'est pas coché. La demande de l'utilisateur est traitée par l'assistant (souvent en
  ligne) ; Kodifin n'envoie rien hors du réseau local et ne lui transmet ni adresse ni secret.
- Au lancement, l'application interroge brièvement les Kodi, Jellyfin, Emby et UPnP enregistrés pour
  ouvrir la télécommande de celui qui lit (réglable). Un appareil protégé par un identifiant n'est
  contacté d'office que sur un réseau où l'utilisateur s'est déjà connecté, reconnu par une
  empreinte hachée gardée sur l'appareil, sans localisation.
- Pochettes UPnP/DLNA et Chromecast : téléchargées seulement depuis l'appareil lui-même ou un
  hôte du réseau local ; celles d'un CDN public (YouTube, Spotify…) ne sont pas affichées.
- Mots de passe Jellyfin/Emby : échangés contre un jeton puis supprimés. Le mot de passe
  Kodi (authentification HTTP Basic) est chiffré par une clé de l'Android Keystore, dans le stockage
  privé de l'application, exclu des sauvegardes.

## Limites connues

- **AirPlay 2** (appairage HomeKit) non pris en charge : seuls les récepteurs acceptant AirPlay 1 vidéo.
- **Fire TV** : nécessite d'activer le débogage ADB et d'accepter la clé de Kodifin sur le téléviseur.
- **Chromecast** : dépend des Google Play Services (SDK officiel).
- Le trafic HTTP en clair est autorisé sur le réseau local (Kodi, UPnP, Roku, AirPlay ne proposent pas TLS).

## Architecture

```
app/                 UI Jetpack Compose (Material 3), découverte, persistance DataStore
core/model/          contrat RemoteController, Device, utilitaires HTTP (OkHttp)
protocol/kodi        JSON-RPC HTTP + WebSocket
protocol/mediaserver Jellyfin / Emby
protocol/plex        plex.tv (PIN), GDM, contrôle du lecteur
protocol/upnp        SSDP, description UPnP, SOAP AVTransport / RenderingControl
protocol/roku        ECP
protocol/airplay     AirPlay 1
protocol/firetv      ADB (dadb)
feature/cast         Google Cast (MediaRouter + CastContext)
```

Les modules `protocol/*` sont des bibliothèques Kotlin/JVM pures, testées sans émulateur
(MockWebServer, faux transports).

## Build

Prérequis : JDK 17+ et SDK Android (plateforme 37.2 pour la compilation).

```bash
./gradlew test testDebugUnitTest lint assembleDebug
```

Couverture de code (Kover, tous modules agrégés) :

```bash
./gradlew koverHtmlReport   # rapport : build/reports/kover/html/index.html
```

Essai de l'APK optimisé (R8), signé, sur l'appareil ou l'émulateur branché : ouverture et exécution d'un worker.

```bash
bash scripts/smoke-release.sh app/build/outputs/apk/release/app-release.apk
```

## Release signée

La clé d'envoi est une clé **RSA 4096** (alias `kodifin-upload`, PKCS12) ; l'APK est signé en
v2 + v3 (+ v4), et Google Play re-signe l'AAB avec sa propre clé. En local, créer un `keystore.properties` à la racine (ignoré par git) :

```properties
storeFile=/chemin/vers/kodifin-upload.p12
storePassword=…
keyAlias=kodifin-upload
keyPassword=…
```

Ou par variables d'environnement : `KODIFIN_STORE_FILE`, `KODIFIN_STORE_PASSWORD`, `KODIFIN_KEY_ALIAS`,
`KODIFIN_KEY_PASSWORD`. Sans l'un ni l'autre, `assembleRelease` produit un APK non signé.

**Publier une version** : `git tag v1.2.3 && git push origin v1.2.3` (ou créer la release
depuis l'interface GitHub), sur un commit déjà fusionné dans `main` : le workflow refuse les autres.
`.github/workflows/release.yml` rejoue tests et lint et construit l'APK et l'AAB dans un job sans
secret, les signe sur une machine neuve sans Gradle, vérifie que leur certificat est bien celui
attendu (empreinte SHA-256 épinglée dans le workflow), essaie l'APK signé sur un émulateur, puis les
publie sur la release avec leurs sommes SHA-256. Un commit ne porte qu'un tag de version (le
`versionCode` en dépend). Pour reprendre
un tag : `gh workflow run release.yml -f version=v1.2.3`, avec `--ref v1.2.3` en plus si ce tag est
antérieur aux scripts de contrôle actuels. La release contient :

| Fichier | Usage |
|---|---|
| `kodifin-X.Y.Z.apk` | Installation directe (signé) |
| `kodifin-X.Y.Z.aab` | Publication sur un store (Android App Bundle signé) |
| `kodifin-X.Y.Z-unsigned.apk` | Re-signature par un tiers, vérification de reproductibilité |
| `kodifin-X.Y.Z-unsigned.aab` | Bundle non signé, à signer avec sa propre clé d'envoi |
| `kodifin-X.Y.Z-mapping.txt` | Lecture des traces d'exception de la version minifiée |
| `kodifin-X.Y.Z.sha256` | Sommes SHA-256 des autres fichiers |

Le tag donne le `versionName`, le nombre de commits le `versionCode`.

Secrets requis (`Settings ▸ Secrets and variables ▸ Actions`) — sans eux, la release échoue :

| Secret | Contenu |
|---|---|
| `KEYSTORE_BASE64` | `base64 -w0 kodifin-upload.p12` |
| `KEYSTORE_PASSWORD` | mot de passe du keystore |
| `KEY_ALIAS` | `kodifin-upload` |
| `KEY_PASSWORD` | mot de passe de la clé (identique en PKCS12) |

## Publication sur Google Play

Après la release GitHub, le job `play` de `release.yml` envoie l'AAB signé (et `mapping.txt`)
sur Google Play par l'API Android Publisher (`scripts/play-upload.sh` : curl + openssl, aucune
action tierce ne voit la clé). Il ne tourne que si le secret `PLAY_SERVICE_ACCOUNT_JSON` existe.

Mise en place (une fois) :

1. Google Cloud : créer un projet, activer l'**API Google Play Android Developer**, créer un
   compte de service et une clé JSON.
2. Play Console ▸ Utilisateurs et autorisations : inviter l'adresse du compte de service, avec
   l'autorisation « Publier des versions dans des canaux de test » (et « en production » si
   besoin), limitée à Kodifin.
3. GitHub ▸ Settings ▸ Secrets and variables ▸ Actions : secret `PLAY_SERVICE_ACCOUNT_JSON` =
   contenu du fichier JSON (puis supprimer le fichier local).
4. Facultatif, variables du dépôt : `PLAY_TRACK` (`internal` par défaut, `alpha`, `beta`,
   `production`) et `PLAY_RELEASE_STATUS` (`draft` par défaut ; `completed` déploie
   directement, accepté seulement une fois l'appli publiée sur Google Play).

Par défaut, chaque tag crée donc une version **brouillon** sur la piste de test interne, à
valider dans la Play Console. Une pré-version (suffixe `-rc1`, ou case cochée sur la release GitHub)
va toujours sur la piste `internal`.

## CI / sécurité

- **CI** (`.github/workflows/ci.yml`) : tests unitaires, lint, build debug et release,
  contrôle anti-pistage (le build release y reste non signé : aucun secret n'est exposé
  aux PR), scan CVE (inventaire CycloneDX analysé par OSV-Scanner,
  aussi lancé chaque semaine ; le badge `.github/badges/cve.svg` donne le nombre de
  vulnérabilités connues sur `main`). Le graphe de dépendances pour les alertes Dependabot
  est soumis par `dependency-graph.yml` quand les fichiers Gradle changent, et chaque semaine.
- **Couverture** : rapport Kover agrégé publié en artefact `coverage` ; sur `main`, le badge
  `.github/badges/coverage.svg` est recalculé et commité par la CI s'il change (aucun
  service externe type Codecov).
- **Dependabot** (`.github/dependabot.yml`) : mises à jour mensuelles de Gradle et des
  GitHub Actions, plus les mises à jour de sécurité. Une version n'est
  proposée que quelques jours après sa publication (`cooldown`), ce qui laisse le temps de
  retirer une version compromise avant la fusion automatique.
- Les actions GitHub sont épinglées par SHA de commit ; le binaire OSV-Scanner est
  vérifié par empreinte SHA-256 avant exécution (version et empreinte dans `scripts/osv-scan.sh`,
  partagé par la CI et la release, à mettre à jour à la main).
- **Fusion automatique** (`.github/workflows/dependabot-automerge.yml`) : une PR
  Dependabot est fusionnée (squash) dès que tous les jobs de la CI sont verts sur son
  dernier commit, si tous ses commits sont de Dependabot. La fusion utilisant le
  `GITHUB_TOKEN`, elle ne déclenche rien sur `main` d'elle-même : le workflow relance ensuite
  la CI et `dependency-graph.yml`.
