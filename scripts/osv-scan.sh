#!/usr/bin/env bash
# Scan CVE de l'inventaire CycloneDX (./gradlew cyclonedxBom) par OSV-Scanner, partagé par
# ci.yml et release.yml. Binaire Linux amd64 (runners GitHub).
#
# Usage : scripts/osv-scan.sh [bom.json] [résultats.json]
# Écrit le nombre de vulnérabilités distinctes sur la dernière ligne de la sortie et, en CI,
# dans GITHUB_OUTPUT (count=N). Code 0 même s'il en trouve : c'est à l'appelant de décider
# (la CI publie le badge avant d'échouer) ; code non nul seulement si le scan lui-même échoue.
set -euo pipefail

cd "$(dirname "$0")/.."

OSV_VERSION=v2.7.0
# Empreinte du binaire osv-scanner_linux_amd64 publié pour OSV_VERSION
# (osv-scanner_SHA256SUMS de la release) : à mettre à jour avec la version.
OSV_SHA256=160c6253e2922e9e0a6a9771c5c4c40a4b3c6090b34a3cdd5e80c96cc2e4218b

bom="${1:-build/reports/cyclonedx/bom.json}"
results="${2:-osv-results.json}"

[[ -s "$bom" ]] || { echo "::error::Inventaire $bom introuvable (lancer ./gradlew cyclonedxBom)"; exit 1; }

# Binaire téléchargé puis vérifié : un exécutable altéré ne doit jamais être lancé.
bin_dir="$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/osv.XXXXXX")"
trap 'rm -rf "$bin_dir"' EXIT
scanner="$bin_dir/osv-scanner"
curl -sSfL --retry 3 -o "$scanner" \
  "https://github.com/google/osv-scanner/releases/download/${OSV_VERSION}/osv-scanner_linux_amd64"
echo "${OSV_SHA256}  $scanner" | sha256sum --check --strict
chmod +x "$scanner"

# OSV-Scanner sort en 1 s'il trouve une vulnérabilité, autre chose s'il plante.
rm -f "$results"
rc=0
"$scanner" scan source --lockfile "$bom" --format json --output "$results" || rc=$?
if [[ "$rc" -gt 1 ]] || [[ ! -s "$results" ]]; then
  # Ni rapport ni succès : le scanner a planté. Afficher « 0 » serait mentir.
  echo "::error::OSV-Scanner a échoué (code $rc) sans produire de rapport"
  exit 1
fi

# OSV regroupe sous un même « group » les identifiants alias d'une même faille (CVE, GHSA…) :
# on compte les groupes.
n="$(jq '[.results[]?.packages[]?.groups[]?] | length' "$results")"
if [[ "$n" -gt 0 ]]; then
  jq -r '.results[]?.packages[]? | "\(.package.name) \(.package.version) : \([.groups[]?.ids[0]] | join(", "))"' "$results"
fi
if [[ -n "${GITHUB_OUTPUT:-}" ]]; then
  echo "count=$n" >> "$GITHUB_OUTPUT"
fi
echo "Vulnérabilités distinctes : $n"
