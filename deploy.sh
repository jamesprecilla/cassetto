#!/bin/bash
# Compila l'app e pubblica app e server sul computer scritto in deploy.env. Con "server" salta l'app.
set -euo pipefail
cd "$(dirname "$0")"
[ -f deploy.env ] || { echo "Manca deploy.env: copia deploy.env.example e scrivi dove pubblicare." >&2; exit 1; }
. ./deploy.env
: "${CASSETTO_HOST:?manca in deploy.env}"
dir=${CASSETTO_DIR:-docker/cassetto}
ssh "$CASSETTO_HOST" "mkdir -p '$dir/app'"
if [ "${1:-}" != server ]; then
  if [ "$(uname)" = Darwin ]; then
    JAVA_HOME=${JAVA_HOME:-$(/usr/libexec/java_home -v 17)}
    ANDROID_HOME=${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}
    export JAVA_HOME ANDROID_HOME
  fi
  (cd android && ./gradlew -q testDebugUnitTest assembleRelease)
  rsync -a android/app/build/outputs/apk/release/app-release.apk "$CASSETTO_HOST:$dir/app/cassetto.apk"
fi
rsync -a --exclude .env --exclude app --exclude files server/ "$CASSETTO_HOST:$dir/"
# Su un Mac, via ssh, i programmi di Docker Desktop non sono nel PATH.
ssh "$CASSETTO_HOST" "export PATH=\$PATH:/usr/local/bin:/Applications/Docker.app/Contents/Resources/bin; cd '$dir' && docker compose up -d --build --quiet-pull"
