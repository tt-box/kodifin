#!/usr/bin/env bash
# Essai de l'APK optimisé (R8) sur l'appareil ou l'émulateur branché : installation, ouverture, puis
# exécution d'un worker WorkManager. Les tests unitaires ne voient pas ce que R8 supprime à tort
# (constructeurs appelés par réflexion, par exemple).
#
# Usage : scripts/smoke-release.sh <apk signé>
# ANDROID_SERIAL choisit l'appareil s'il y en a plusieurs. L'application déjà installée est mise à
# jour, jamais désinstallée : une version signée par une autre clé fait échouer l'essai.
set -euo pipefail

PKG=io.github.ttbox.kodifin
START_TIMEOUT=60
ALIVE_SECONDS=10
WORKER_TIMEOUT=60

apk="${1:?usage : scripts/smoke-release.sh <apk signé>}"
[[ -f "$apk" ]] || { echo "::error::APK introuvable : $apk"; exit 1; }

adb="$(command -v adb || true)"
[[ -n "$adb" ]] || adb="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}/platform-tools/adb"
[[ -x "$adb" ]] || { echo "::error::adb introuvable"; exit 1; }

since=""

# Aucun appel adb ne peut bloquer le script.
device() { timeout 60 "$adb" "$@" | tr -d '\r'; }

app_pid() { device shell pidof "$PKG" || true; }

logs() { device logcat -d -b main,system,crash -T "$since"; }

fail() {
  echo "::error::$1"
  if [[ -n "$since" ]]; then
    echo "--- Journal de l'appareil ---"
    logs | grep -E "$PKG|AndroidRuntime|WM-|DEBUG  *:" | tail -n 200 || true
  fi
  exit 1
}

# Plantage Java (« Process: … ») ou natif (« >>> … <<< »). Here-string et non tube : avec pipefail,
# `grep -q` ferme le tube tôt et la commande en amont échoue.
check_crash() {
  local journal
  journal="$(logs)" || fail "Journal de l'appareil illisible"
  if grep -qE "Process: $PKG(,|:|$)|>>> $PKG(:[^ ]+)? <<<" <<< "$journal"; then
    fail "L'application a planté"
  fi
}

check_alive() {
  local now
  now="$(app_pid)"
  [[ "$now" = "$pid" ]] || fail "Le processus de l'application s'est arrêté (PID $pid, puis « $now »)"
}

timeout 60 "$adb" wait-for-device || fail "Aucun appareil prêt"
echo "Installation de $apk"
timeout 300 "$adb" install -r "$apk" || fail "Installation refusée"

device shell am force-stop "$PKG"
# Secondes depuis 1970 avec décimales : sans elles, logcat lirait un nombre de lignes.
since="$(device shell date +%s).000"
[[ "$since" =~ ^[0-9]+\.000$ ]] || { since=""; fail "Heure de l'appareil illisible"; }

started="$(device shell am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER \
  -n "$PKG/.MainActivity" 2>&1)" || fail "Ouverture refusée : $started"
if grep -q "^Error" <<< "$started"; then fail "Ouverture refusée : $started"; fi

deadline=$((SECONDS + START_TIMEOUT))
pid=""
until [[ -n "$pid" ]]; do
  check_crash
  (( SECONDS < deadline )) || fail "L'application n'a pas démarré en $START_TIMEOUT s"
  pid="$(app_pid)"
  [[ -n "$pid" ]] || sleep 1
done

echo "Application ouverte (PID $pid)"
deadline=$((SECONDS + ALIVE_SECONDS))
while (( SECONDS < deadline )); do
  check_alive
  sleep 1
done
check_alive
check_crash
echo "Toujours ouverte après $ALIVE_SECONDS s"

# Récepteur de WorkManager réservé au shell (permission DUMP) : il lance DiagnosticsWorker.
device shell am broadcast -a androidx.work.diagnostics.REQUEST_DIAGNOSTICS \
  -n "$PKG/androidx.work.impl.diagnostics.DiagnosticsReceiver" > /dev/null \
  || fail "Diagnostic de WorkManager refusé"

deadline=$((SECONDS + WORKER_TIMEOUT))
until journal="$(logs)" && grep -qE "Worker result SUCCESS for .*DiagnosticsWorker" <<< "$journal"; do
  check_alive
  (( SECONDS < deadline )) || fail "Aucun worker réussi en $WORKER_TIMEOUT s"
  sleep 1
done

check_alive
check_crash
echo "OK : l'APK optimisé s'ouvre et exécute un worker."
