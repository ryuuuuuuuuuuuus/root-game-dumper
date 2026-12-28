#!/bin/sh
# Rebuilds the dex inside panel.sh. Needs a JDK and:
#   FRAMEWORK     full Android framework jar with the hidden classes (Robolectric "android-all" for Android 17)
#   R8_JAR        r8.jar (for D8)
#   LAMBDA_STUBS  core-lambda-stubs.jar from the SDK build-tools
#   ANDROID_JAR   platform android.jar, for the java.* classes android-all lacks
set -eu
cd "$(dirname "$0")"
: "${FRAMEWORK:?}" "${ANDROID_JAR:?}" "${R8_JAR:?}" "${LAMBDA_STUBS:?}"
rm -rf build && mkdir -p build/classes build/dex
javac -Xlint:all,-options,-deprecation -Werror -source 8 -target 8 -bootclasspath "$FRAMEWORK:$ANDROID_JAR:$LAMBDA_STUBS" -d build/classes src/*.java
java -cp "$R8_JAR" com.android.tools.r8.D8 --release --min-api 26 --lib "$ANDROID_JAR" --classpath "$FRAMEWORK" --output build/dex build/classes/*.class
base64 build/dex/classes.dex > build/dex.b64
# Replace everything between the DEX_END markers in panel.sh.
awk 'FNR == NR { dex = dex $0 "\n"; next }
     /^DEX_END$/ { printf "%s", dex; skip = 0 }
     !skip { print }
     /<<.DEX_END./ { skip = 1 }' build/dex.b64 panel.sh > build/panel.sh
cat build/panel.sh > panel.sh
echo "Built panel.sh"
