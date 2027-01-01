#!/usr/bin/env bash
# Build entirely with Google's Android SDK and a JDK. No downloaded project dependencies.
set -euo pipefail
cd "$(dirname "$0")"
: "${ANDROID_HOME:=${ANDROID_SDK_ROOT:-}}"
: "${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK}"
TOOLS="$ANDROID_HOME/build-tools/${BUILD_TOOLS_VERSION:-35.0.1}"
ANDROID_JAR="$ANDROID_HOME/platforms/android-35/android.jar"
if [ -d "${JAVA_HOME_17_X64:-}" ]; then
  export JAVA_HOME="$JAVA_HOME_17_X64"
  export PATH="$JAVA_HOME/bin:$PATH"
fi
mkdir -p out
T="$(mktemp -d "$PWD/out/build.XXXXXXXX")"
trap 'rm -rf -- "$T"' EXIT
SRC="$PWD/app/src/main"
CLASSES="$T/classes"
mkdir -p "$CLASSES" "$T/gen" "$T/dex"
test -s "$SRC/assets/catalog.json.gz"
gzip -t "$SRC/assets/catalog.json.gz"
"$TOOLS/aapt2" compile --dir "$SRC/res" -o "$T/res.zip"
"$TOOLS/aapt2" link -I "$ANDROID_JAR" --manifest "$SRC/AndroidManifest.xml" --java "$T/gen" -A "$SRC/assets" -R "$T/res.zip" --auto-add-overlay -o "$T/base.apk"
find "$SRC/java" "$T/gen" -name '*.java' -print0 | xargs -0 javac -encoding UTF-8 --release 8 -cp "$ANDROID_JAR" -d "$CLASSES"
if test -f tests/RouteTests.java; then
  mkdir -p "$T/tests"
  javac --release 8 -encoding UTF-8 -cp "$CLASSES:$ANDROID_JAR" -d "$T/tests" tests/*Tests.java
  for suite in tests/*Tests.java; do
    java -ea -cp "$T/tests:$CLASSES:$ANDROID_JAR" "app.pora.$(basename "$suite" .java)"
  done
fi
jar cf "$T/code.jar" -C "$CLASSES" .
"$TOOLS/d8" --min-api 26 --release --lib "$ANDROID_JAR" --output "$T/dex" "$T/code.jar"
(cd "$T/dex" && zip -q -0 "$T/base.apk" classes*.dex)
"$TOOLS/zipalign" -f -p 4 "$T/base.apk" "$T/aligned.apk"
# Keep the optional local signing key out of Git. CI uses an ephemeral test key.
KEY="${PORA_KEYSTORE:-out/local-test.p12}"
if [[ -z "${PORA_KEYSTORE:-}" && ! -f "$KEY" ]]; then
  keytool -genkeypair -noprompt -storetype PKCS12 -keystore "$KEY" -alias pora \
    -dname "CN=Pora Android Test" -keyalg RSA -keysize 3072 -validity 3650 -storepass android
fi
if [[ -n "${PORA_KEYSTORE:-}" ]]; then : "${PORA_PASSWORD:?Missing PORA_PASSWORD}"; fi
export PORA_PASSWORD="${PORA_PASSWORD:-android}"
APK="out/Pora-0.1.0-alpha.2.apk"
"$TOOLS/apksigner" sign --ks "$KEY" --ks-key-alias "${PORA_ALIAS:-pora}" --ks-pass env:PORA_PASSWORD --out "$APK" "$T/aligned.apk"
"$TOOLS/apksigner" verify --verbose --print-certs "$APK"
"$TOOLS/zipalign" -c -p 4 "$APK"
"$TOOLS/aapt2" dump badging "$APK" > "$T/badging.txt"
grep -E '^(package:|application-label:|sdkVersion:|targetSdkVersion:|launchable-activity:)' "$T/badging.txt"
sha256sum "$APK" | tee "$APK.sha256"
