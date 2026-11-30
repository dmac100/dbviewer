#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

if [[ ! -f target/dbviewer.jar ]] || [[ -n "$(find src pom.xml -newer target/dbviewer.jar -print -quit 2>/dev/null)" ]]; then
    mvn -q package
fi

exec java -jar target/dbviewer.jar "$@"
