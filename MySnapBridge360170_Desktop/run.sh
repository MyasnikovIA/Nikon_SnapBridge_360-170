#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"
if [ ! -f target/classes/ru/miacomsoft/nikon/Main.class ]; then
    sh build.sh
fi
exec java -cp target/classes ru.miacomsoft.nikon.Main
