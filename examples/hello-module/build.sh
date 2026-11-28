#!/usr/bin/env bash
# Baut hello-module.jar gegen das Cloud-JAR. Aufruf aus diesem Ordner: ./build.sh ../../target/CloudSystemTest.jar
set -euo pipefail
CLOUD_JAR="${1:?Pfad zum CloudSystemTest.jar angeben}"
rm -rf out && mkdir -p out
javac -cp "$CLOUD_JAR" -d out $(find src -name '*.java')
cp module.json out/
(cd out && jar cf ../hello-module.jar .)
echo "Fertig: hello-module.jar -> nach <cloud>/modules/ kopieren, dann in der Cloud-Konsole: modules reload, modules trust HelloModule"
