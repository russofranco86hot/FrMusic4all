#!/usr/bin/env bash
# FrApps — prepara firma genérica y versión automática para Gradle. Lo llama el workflow justo después del checkout.
# Secretos de GitHub (mismos nombres en todos los repos): KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
if [ -z "${FRAPPS_KEYSTORE_BASE64:-}" ] || [ -z "${FRAPPS_KEYSTORE_PASSWORD:-}" ] || [ -z "${FRAPPS_KEY_ALIAS:-}" ]; then
  echo "::warning::FrApps: faltan secretos de firma; se usa la firma propia del repo (puede no coincidir con las otras apps)"
  exit 0
fi
KS="${RUNNER_TEMP:-/tmp}/frapps.jks"
echo "$FRAPPS_KEYSTORE_BASE64" | base64 -d > "$KS"
mkdir -p "$HOME/.gradle/init.d"
cp "$DIR/frapps.init.gradle" "$HOME/.gradle/init.d/frapps.init.gradle"
COUNT="$(git rev-list --count HEAD)"
{
  echo "FRAPPS_KEYSTORE_PATH=$KS"
  echo "FRAPPS_KEYSTORE_PASSWORD=$FRAPPS_KEYSTORE_PASSWORD"
  echo "FRAPPS_KEY_ALIAS=$FRAPPS_KEY_ALIAS"
  echo "FRAPPS_KEY_PASSWORD=${FRAPPS_KEY_PASSWORD:-$FRAPPS_KEYSTORE_PASSWORD}"
  echo "FRAPPS_BUILD_COUNT=$COUNT"
} >> "$GITHUB_ENV"
echo "FrApps: firma lista (alias $FRAPPS_KEY_ALIAS), commits=$COUNT"
