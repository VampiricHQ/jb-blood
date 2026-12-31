#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
export IDE=${IDE:-$HOME/.local/share/JetBrains/Toolbox/apps/rubymine}
./build.sh
sandbox="$PWD/build/sandbox"
mkdir -p "$sandbox"/{config,system,plugins/jb-blood/lib}
fixture=$(mktemp -d "$PWD/build/fixture-XXXXXXXX")
linked=false
cleanup() {
  if [[ "$linked" == true ]]; then unlink "$sandbox/config/rubymine.key"; fi
  rm -rf "$fixture"
}
trap cleanup EXIT
cp -R test/sample "$fixture/"
cp test/preview.blood "$fixture/"
if [[ -n ${VAMPIRIC_HOME:-} ]]; then
  mkdir "$fixture/framework"
  (cd "$VAMPIRIC_HOME/framework"
    find . -type d \( -name .blood -o -name .idea -o -name node_modules \) -prune -o \
      -type f \( -name '*.blood' -o -name package.lock -o -name blood-lint.json \) -print0 |
      tar --null -T - -cf -
  ) | tar -xf - -C "$fixture/framework"
  test -f "$fixture/framework/server/api.blood"
fi
timeout 20 python3 test/lsp.py "$fixture/sample/main.blood"
rm -rf build/test-classes
cp -R build/classes build/test-classes
"$IDE/jbr/bin/javac" -proc:none -cp "build/classes:$IDE/lib/*:$IDE/plugins/platform-testRunner-plugin/lib/modules/*:$IDE/plugins/jcef-plugin/lib/modules/*" -d build/test-classes test/*.java
sed -i '/<extensions default/a\    <appStarter id="bloodSmokeHeadless" implementation="blood.Smoke"/>' build/test-classes/META-INF/plugin.xml
rm -rf "$sandbox/plugins/jb-blood/native"
if [[ -d build/jb-blood/native ]]; then
  cp -R build/jb-blood/native "$sandbox/plugins/jb-blood/native"
fi
jar="$sandbox/plugins/jb-blood/lib/blood.jar"
rm -f "$jar"
(cd build/test-classes && zip -qr "$jar" .)
cat > "$sandbox/idea.properties" <<PROPS
idea.config.path=$sandbox/config
idea.system.path=$sandbox/system
idea.plugins.path=$sandbox/plugins
idea.log.path=$sandbox/log
PROPS
export RUBYMINE_PROPERTIES="$sandbox/idea.properties"
key="$HOME/.config/JetBrains/RubyMine2026.3/rubymine.key"
if [[ -f "$key" && ! -e "$sandbox/config/rubymine.key" ]]; then
  ln -s "$key" "$sandbox/config/rubymine.key"
  linked=true
fi
JAVA_TOOL_OPTIONS="-Djava.awt.headless=${HEADLESS:-true}" timeout 480 "$IDE/bin/rubymine.sh" bloodSmokeHeadless "$fixture/sample/main.blood"
