#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"
mkdir -p target/classes
find src/main/java -name '*.java' -print0 | xargs -0 javac --release 17 -encoding UTF-8 -d target/classes
jar --create --file target/MySnapBridge360170-Desktop.jar \
    --main-class ru.miacomsoft.nikon.Main -C target/classes .
echo "Built target/MySnapBridge360170-Desktop.jar"
