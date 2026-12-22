#!/usr/bin/env bash
# Démarre un émulateur Android sans écran sur un runner Linux (KVM) et attend la fin du démarrage.
# Prépare scripts/smoke-release.sh dans les workflows. L'émulateur reste lancé après le script : le
# runner l'arrête à la fin du job.
#
# Usage : scripts/start-emulator.sh
set -euo pipefail

IMAGE="system-images;android-36;google_apis;x86_64"
AVD=kodifin
BOOT_TIMEOUT=420

sdk="${ANDROID_HOME:?ANDROID_HOME manquant}"
work="${RUNNER_TEMP:-${TMPDIR:-/tmp}}"
log="$work/emulator.log"
tools="$sdk/cmdline-tools/latest/bin"
# avdmanager et emulator ne cherchent pas les AVD au même endroit quand XDG_CONFIG_HOME est défini.
export ANDROID_AVD_HOME="$work/avd"
mkdir -p "$ANDROID_AVD_HOME"

fail() {
  echo "::error::$1"
  if [[ -f "$log" ]]; then
    echo "--- Journal de l'émulateur ---"
    tail -n 100 "$log"
  fi
  exit 1
}

# Les runners GitHub exposent KVM, mais pas à l'utilisateur courant.
if [[ ! -w /dev/kvm ]]; then
  echo 'KERNEL=="kvm", GROUP="kvm", MODE="0666", OPTIONS+="static_node=kvm"' \
    | sudo tee /etc/udev/rules.d/99-kvm4all.rules > /dev/null
  sudo udevadm control --reload-rules
  sudo udevadm trigger --name-match=kvm
  sudo udevadm settle --timeout=10 || true
fi
[[ -w /dev/kvm ]] || fail "KVM indisponible : l'émulateur serait trop lent"

# `yes` est tué par la fermeture du tube : son code ne compte pas, l'installation tranche.
yes 2> /dev/null | "$tools/sdkmanager" --licenses > /dev/null 2>&1 || true
installed=false
for _ in 1 2 3; do
  if timeout 420 "$tools/sdkmanager" --install platform-tools emulator "$IMAGE" < /dev/null > "$log" 2>&1; then
    installed=true
    break
  fi
  sleep 5
done
[[ "$installed" = true ]] || fail "Installation de l'image système impossible : $IMAGE"

echo no | "$tools/avdmanager" create avd --force --name "$AVD" --package "$IMAGE" --device pixel_6 > "$log" 2>&1 \
  || fail "Création de l'émulateur impossible"

"$sdk/emulator/emulator" -avd "$AVD" -no-window -no-audio -no-boot-anim -no-snapshot -no-metrics \
  -gpu swiftshader -camera-back none -camera-front none -memory 4096 > "$log" 2>&1 < /dev/null &
emulator_pid=$!

adb="$sdk/platform-tools/adb"
deadline=$((SECONDS + BOOT_TIMEOUT))
until [[ "$(timeout 15 "$adb" shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" = 1 ]] \
  && timeout 15 "$adb" shell pm path android > /dev/null 2>&1; do
  kill -0 "$emulator_pid" 2> /dev/null || fail "L'émulateur s'est arrêté pendant son démarrage"
  (( SECONDS < deadline )) || fail "L'émulateur n'a pas démarré en $BOOT_TIMEOUT s"
  sleep 2
done
echo "Émulateur prêt."
