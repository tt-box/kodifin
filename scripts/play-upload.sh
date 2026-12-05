#!/usr/bin/env bash
# Envoie un AAB signé sur une piste Google Play via l'API Android Publisher (v3).
#
# Appels HTTP directs (curl, openssl, jq) : aucune action ni bibliothèque tierce ne voit
# la clé du compte de service. Utilisé par .github/workflows/release.yml.
#
# Variables d'environnement :
#   PLAY_SERVICE_ACCOUNT_JSON  chemin du fichier JSON de la clé du compte de service
#   PLAY_PACKAGE               nom du paquet (ex. io.github.ttbox.kodifin)
#   PLAY_AAB                   chemin de l'AAB signé
#   PLAY_MAPPING               chemin de mapping.txt (facultatif)
#   PLAY_TRACK                 piste : internal, alpha, beta, production (défaut : internal)
#   PLAY_STATUS                draft ou completed (défaut : draft). Tant que l'appli n'est
#                              pas publiée sur Google Play, seul « draft » est accepté.
#   PLAY_RELEASE_NAME          nom de la version affiché dans la Play Console (facultatif)
set -euo pipefail

: "${PLAY_SERVICE_ACCOUNT_JSON:?chemin de la clé du compte de service manquant}"
: "${PLAY_PACKAGE:?nom du paquet manquant}"
: "${PLAY_AAB:?AAB manquant}"
TRACK="${PLAY_TRACK:-internal}"
STATUS="${PLAY_STATUS:-draft}"

case "$STATUS" in draft|completed) ;; *) echo "::error::PLAY_STATUS invalide : $STATUS" >&2; exit 1 ;; esac
[ -f "$PLAY_AAB" ] || { echo "::error::AAB introuvable : $PLAY_AAB" >&2; exit 1; }

# PLAY_API_ROOT : uniquement pour les tests (faux serveur local).
ROOT="${PLAY_API_ROOT:-https://androidpublisher.googleapis.com}"
API="$ROOT/androidpublisher/v3/applications/$PLAY_PACKAGE"
UPLOAD="$ROOT/upload/androidpublisher/v3/applications/$PLAY_PACKAGE"

b64url() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }

# Jeton d'accès OAuth 2.0 : JWT signé RS256 par la clé du compte de service (RFC 7523).
access_token() {
  local email key_file token_uri now header claims unsigned signature
  email="$(jq -r .client_email "$PLAY_SERVICE_ACCOUNT_JSON")"
  token_uri="$(jq -r '.token_uri // "https://oauth2.googleapis.com/token"' "$PLAY_SERVICE_ACCOUNT_JSON")"
  key_file="$(mktemp)"
  # La clé privée ne transite que par un fichier temporaire, effacé aussitôt.
  jq -r .private_key "$PLAY_SERVICE_ACCOUNT_JSON" > "$key_file"
  now="$(date +%s)"
  header="$(printf '{"alg":"RS256","typ":"JWT"}' | b64url)"
  claims="$(jq -cn --arg iss "$email" --arg aud "$token_uri" --argjson iat "$now" \
    '{iss: $iss, scope: "https://www.googleapis.com/auth/androidpublisher", aud: $aud, iat: $iat, exp: ($iat + 600)}' | b64url)"
  unsigned="$header.$claims"
  signature="$(printf '%s' "$unsigned" | openssl dgst -sha256 -sign "$key_file" -binary | b64url)"
  rm -f "$key_file"
  curl -sS --fail-with-body --retry 3 "$token_uri" \
    --data-urlencode "grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer" \
    --data-urlencode "assertion=$unsigned.$signature" | jq -r .access_token
}

TOKEN="$(access_token)"
[ -n "$TOKEN" ] && [ "$TOKEN" != null ] || { echo "::error::Jeton d'accès Google non obtenu" >&2; exit 1; }
echo "::add-mask::$TOKEN"

# Le jeton passe par un fichier d'en-têtes : jamais en argument de ligne de commande.
AUTH="$(mktemp)"
trap 'rm -f "$AUTH"' EXIT
printf 'Authorization: Bearer %s\n' "$TOKEN" > "$AUTH"

# --fail-with-body : en cas d'erreur, le message de l'API (sans secret) reste lisible dans le journal.
call() { curl -sS --fail-with-body --retry 3 -H @"$AUTH" "$@"; }

EDIT_ID="$(call -X POST -H 'Content-Type: application/json' -d '{}' "$API/edits" | jq -r .id)"
echo "Modification Play ouverte : $EDIT_ID"

VERSION_CODE="$(call -X POST -H 'Content-Type: application/octet-stream' \
  --data-binary @"$PLAY_AAB" "$UPLOAD/edits/$EDIT_ID/bundles?uploadType=media" | jq -r .versionCode)"
echo "AAB envoyé : versionCode $VERSION_CODE"

if [ -n "${PLAY_MAPPING:-}" ] && [ -f "$PLAY_MAPPING" ]; then
  call -X POST -H 'Content-Type: application/octet-stream' --data-binary @"$PLAY_MAPPING" \
    "$UPLOAD/edits/$EDIT_ID/apks/$VERSION_CODE/deobfuscationFiles/proguard?uploadType=media" > /dev/null
  echo "Fichier de désobfuscation envoyé"
fi

release="$(jq -cn --arg track "$TRACK" --arg status "$STATUS" --arg name "${PLAY_RELEASE_NAME:-}" \
  --arg code "$VERSION_CODE" \
  '{track: $track, releases: [{versionCodes: [$code], status: $status} + (if $name == "" then {} else {name: $name} end)]}')"
call -X PUT -H 'Content-Type: application/json' -d "$release" "$API/edits/$EDIT_ID/tracks/$TRACK" > /dev/null
echo "Piste $TRACK : versionCode $VERSION_CODE ($STATUS)"

call -X POST "$API/edits/$EDIT_ID:commit" > /dev/null
echo "Modification Play validée"
