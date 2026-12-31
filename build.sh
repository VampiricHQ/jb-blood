#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
IDE=${IDE:-$HOME/.local/share/JetBrains/Toolbox/apps/rubymine}
mkdir -p build/jb-blood/lib
rm -rf build/jb-blood/native
if [[ ${JB_BLOOD_PORTABLE:-0} != 1 && $(uname -sm) == "Linux x86_64" ]]; then
    native/build.sh
    cp -R build/native build/jb-blood/native
fi
rm -rf build/classes
"$IDE/jbr/bin/javac" -proc:none -Xlint:deprecation -cp "$IDE/lib/*:$IDE/plugins/platform-testRunner-plugin/lib/modules/*:$IDE/plugins/jcef-plugin/lib/modules/*:$IDE/plugins/mcpserver-plugin/lib/*" -d build/classes src/blood/*.java
cp -R resources/. build/classes/
cp LICENSE build/classes/META-INF/LICENSE
rm -f build/jb-blood/lib/blood.jar build/jb-blood.zip
(cd build/classes && zip -qr ../jb-blood/lib/blood.jar .)
(cd build && zip -q1r jb-blood.zip jb-blood)
