#!/usr/bin/env bash
# Échoue si une bibliothèque de mesure d'audience, de publicité, de rapport de plantage
# ou de télémétrie se trouve dans le classpath d'exécution de la version release.
set -euo pipefail

cd "$(dirname "$0")/.."

BLOCKLIST='com\.google\.firebase:firebase-(analytics|crashlytics|perf|messaging|inappmessaging|config|installations|sessions)
com\.google\.firebase:firebase-encoders
com\.google\.android\.datatransport
com\.google\.android\.gms:play-services-(measurement|analytics|ads|ads-identifier|appset|clearcut|phenotype)
com\.google\.android\.play:core-common
io\.sentry
com\.bugsnag
com\.instabug
com\.newrelic
com\.microsoft\.appcenter
com\.facebook\.(android|sdk)
com\.appsflyer
com\.adjust\.sdk
io\.branch
com\.mixpanel
com\.amplitude
com\.segment
com\.flurry
com\.onesignal
org\.matomo
org\.piwik
com\.yandex\.android:mobmetricalib
com\.huawei\.hms:hianalytics'

CLASS_BLOCKLIST='com\.google\.android\.datatransport|com\.google\.firebase\.(analytics|crashlytics|perf|messaging|inappmessaging|remoteconfig|installations|sessions)|com\.google\.android\.gms\.(measurement|ads|appset|clearcut|phenotype)|io\.sentry|com\.bugsnag|com\.instabug|com\.newrelic|com\.microsoft\.appcenter|com\.facebook\.(appevents|ads)|com\.appsflyer|com\.adjust\.sdk|io\.branch|com\.mixpanel|com\.amplitude|com\.segment\.analytics|com\.flurry|com\.onesignal|org\.matomo|org\.piwik|com\.yandex\.metrica|com\.huawei\.hms\.analytics'

# Seuls les stubs no-op de :feature:cast sont tolérés dans le paquet datatransport (le SDK Cast
# référence ces noms à l'exécution). Liste déduite des sources des stubs (classes imbriquées
# comprises) ; DatatransportStubPurityTest garantit qu'ils ne peuvent rien émettre.
STUB_SRC="feature/cast/src/main/java"
stub_classes="$(cd "$STUB_SRC" && find com/google/android/datatransport -name '*.java' | sed -e 's#\.java$##' -e 's#/#.#g' | sort)"
if [[ -z "$stub_classes" ]]; then
  echo "::error::Stubs datatransport introuvables dans $STUB_SRC"
  exit 1
fi

deps="$(./gradlew -q :app:dependencies --configuration releaseRuntimeClasspath | tr -d '\r')"
# Garde-fou : une configuration renommée ou vide donnerait une sortie sans dépendance,
# et le contrôle passerait sans rien vérifier.
# (Here-string et non pipe : avec pipefail, `grep -q` ferme le pipe tôt et printf échoue.)
if ! grep -q 'org\.jetbrains\.kotlin:kotlin-stdlib' <<<"$deps"; then
  echo "::error::Arbre releaseRuntimeClasspath vide ou illisible : contrôle impossible"
  exit 1
fi
found="$(printf '%s\n' "$deps" | grep -E -f <(printf '%s\n' "$BLOCKLIST") | sed -E 's/^[ |+\\-]+//' | sort -u || true)"

if [[ -n "$found" ]]; then
  echo "::error::Dépendances de pistage détectées dans releaseRuntimeClasspath :"
  printf '%s\n' "$found"
  exit 1
fi

# Double vérification sur l'APK final : aucune classe de ces familles ne doit y être
# *définie*, sauf les stubs no-op de :feature:cast (voir
# feature/cast/src/main/java/com/google/android/datatransport). Le SDK Cast garde des
# références vers ces classes, d'où l'option --defined-only pour ne juger que les définitions.
# APK debug : non obfusqué (R8 renommerait les classes en release), mêmes dépendances.
apk="app/build/outputs/apk/debug/app-debug.apk"
analyzer=""
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
for candidate in apkanalyzer ${sdk:+"$sdk/cmdline-tools/latest/bin/apkanalyzer" "$sdk/cmdline-tools/latest/bin/apkanalyzer.bat"}; do
  if command -v "$candidate" >/dev/null 2>&1 || [[ -f "$candidate" ]]; then analyzer="$candidate"; break; fi
done

if [[ -f "$apk" ]]; then
  if [[ -z "$analyzer" ]]; then
    echo "::error::apkanalyzer introuvable : impossible de vérifier l'APK"
    exit 1
  fi
  defined="$("$analyzer" dex packages --defined-only "$apk" | tr -d '\r')"
  if [[ -z "$defined" ]]; then
    echo "::error::apkanalyzer n'a rien renvoyé pour $apk"
    exit 1
  fi
  # Paquets des mêmes familles que BLOCKLIST, vus côté classes (une dépendance peut être
  # embarquée sans figurer sous son nom Maven, par exemple dans un AAR « fat »).
  # Classe autorisée si elle (ou sa classe englobante, avant « $ ») est un fichier de stub. Un « - »
  # (impossible dans un nom Java) marque une classe synthétique de D8 (ex. TransportRuntime-IA).
  leaks="$(printf '%s\n' "$defined" | awk '$1 == "C"' | grep -E "$CLASS_BLOCKLIST" \
    | awk 'NR == FNR { ok[$0] = 1; next } { c = $NF; sub(/[$-].*/, "", c); if (!(c in ok)) print }' <(printf '%s\n' "$stub_classes") - || true)"
  if [[ -n "$leaks" ]]; then
    echo "::error::Classes de télémétrie présentes dans $apk :"
    printf '%s\n' "$leaks" | head -20
    exit 1
  fi
elif [[ -n "${CI:-}" ]]; then
  # En CI, l'APK doit exister (assembleDebug précède) : son absence masquerait le contrôle.
  echo "::error::$apk introuvable : lancer assembleDebug avant ce script"
  exit 1
else
  echo "Avertissement : $apk absent, vérification des classes de l'APK ignorée (lancer assembleDebug)."
fi

echo "OK : aucune dépendance de pistage."
