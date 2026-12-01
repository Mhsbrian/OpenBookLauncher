#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# OpenBook Launcher's JVM unit tests: the code in com.android.launcher3.openbook that needs no Android framework
# (today the icon-pack parser, its limits and the check on /icon_theme writes), compiled with javac and run with
# JUnit 4. Launcher3 itself only builds inside an AOSP tree, so these sources are compiled on their own.
#
# usage: openbook/ci/unit-tests.sh [JAR_DIR]
#
# JAR_DIR holds the test jars (default: a temporary directory). Missing jars are downloaded from Maven Central and
# every jar is checked against the SHA-256 below before use. Needs a JDK 17 or newer.
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
jars=${1:-$(mktemp -d)}
mkdir -p "$jars"

# name  sha256  url
deps=(
  "junit-4.13.2.jar 8e495b634469d64fb8acfa3495a065cbacc8a0fff55ce1e31007be4c16dc57d3 https://repo1.maven.org/maven2/junit/junit/4.13.2/junit-4.13.2.jar"
  "hamcrest-core-1.3.jar 66fdef91e9739348df7a096aa384a5685f4e875584cce89386a7a47251c4d8e9 https://repo1.maven.org/maven2/org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar"
  # kXML 2 with the XmlPullParser API: the parser Android's own XML pull parser grew from.
  "kxml2-2.3.0.jar f264dd9f79a1fde10ce5ecc53221eff24be4c9331c830b7d52f2f08a7b633de2 https://repo1.maven.org/maven2/net/sf/kxml/kxml2/2.3.0/kxml2-2.3.0.jar"
)

cp=""
for dep in "${deps[@]}"; do
  read -r name sum url <<<"$dep"
  [ -f "$jars/$name" ] || curl -fsSL --retry 3 -o "$jars/$name" "$url"
  echo "$sum  $jars/$name" | sha256sum -c --quiet - || { echo "unit-tests: $name does not match its SHA-256" >&2; exit 1; }
  cp="$cp:$jars/$name"
done
cp=${cp#:}

# The framework-free sources under test, and their tests.
src=(
  "$root/src/com/android/launcher3/openbook/iconpack/AppFilter.java"
  "$root/src/com/android/launcher3/openbook/iconpack/IconImageLimits.java"
  "$root/src/com/android/launcher3/openbook/iconpack/IconThemeWrite.java"
)
mapfile -t tests < <(find "$root/openbook/tests/src" -name '*Test.java' | sort)
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT

javac -Xlint:all -Werror -d "$classes" -cp "$cp" "${src[@]}" "${tests[@]}"
names=()
for t in "${tests[@]}"; do
  rel=${t#"$root/openbook/tests/src/"}
  names+=("$(echo "${rel%.java}" | tr / .)")
done
java -cp "$classes:$cp" org.junit.runner.JUnitCore "${names[@]}"
