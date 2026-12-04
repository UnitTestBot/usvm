#!/usr/bin/env bash
set -euo pipefail

# Usage: scope-deferred-build-overlay.sh usvm_checkout jacodb_checkout frozen_adapter new_overlay
# Use JAVA_HOME for Zulu 11 and put Node 22 and its npm on PATH.
checkout="$(cd "$1" && pwd -P)"
jacodb="$(cd "$2" && pwd -P)"
frozen="$(cd "$3" && pwd -P)"
overlay="$4"
test "$(git -C "$checkout" rev-parse HEAD)" = 9627b15ae251967edcb6e7209e796eb841e578ef
test "$(git -C "$jacodb" rev-parse HEAD)" = ee31f0825838fafefea5570dd7db419fea5c74b8
test "$(node --version)" = v22.23.1
test "$(shasum -a 256 "$frozen/dist/src/class-coverage-source.js" | awk '{print $1}')" = 4a2a222bd61a6ef38760f2571e8c1414ca4948aad9d39205e3d9e10a5afba075
test "$(shasum -a 256 "$frozen/dist/src/module-initialization.js" | awk '{print $1}')" = f1b770e56f0d4dd480240729c0b73fb327bd8b796a2a98b1f1077c5b9ce78c02

(
  cd "$checkout"
  ./gradlew --offline --no-parallel '-Dorg.gradle.jvmargs=-Xmx1g -XX:MaxMetaspaceSize=768m' -PuseLocalJacodb="$jacodb" :usvm-ts-fast-check:installDist
)

dist="$checkout/usvm-ts-fast-check/build/install/usvm-ts-fast-check"
installed="$dist/lib/fast-check-adapter"
mkdir "$overlay"
cp -RP "$installed/dist" "$installed/package.json" "$overlay/"
ln -s "$installed/node_modules" "$overlay/node_modules"
for file in class-coverage-source.js module-initialization.js; do
  cp "$frozen/dist/src/$file" "$overlay/dist/src/$file"
done
cmp "$frozen/dist/src/execute-property.js" "$overlay/dist/src/execute-property.js"
printf 'distribution=%s\nmeasurement_adapter=%s\n' "$dist" "$overlay"
