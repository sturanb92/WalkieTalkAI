#!/bin/bash
# AlliWalkieTalkie spike build — same no-Gradle pipeline as btsignal/namsandwich.
set -e
export JAVA_HOME=~/jdk
export PATH=~/jdk/bin:$PATH
SDK=~/android-sdk
BT=$SDK/build-tools/34.0.0
AJAR=$SDK/platforms/android-34/android.jar
cd "$(dirname "$0")"
rm -rf build
mkdir -p build/classes build/dex

$BT/aapt2 compile --dir res -o build/compiled.zip 2>/dev/null || true
$BT/aapt2 link -o build/base.apk -I $AJAR \
    --manifest AndroidManifest.xml \
    --min-sdk-version 24 --target-sdk-version 34 \
    -A assets \
    --java build/gen build/compiled.zip 2>/dev/null || \
$BT/aapt2 link -o build/base.apk -I $AJAR \
    --manifest AndroidManifest.xml \
    --min-sdk-version 24 --target-sdk-version 34 \
    -A assets \
    --java build/gen

javac -encoding UTF-8 -bootclasspath $AJAR -source 8 -target 8 \
    -d build/classes $(find src build/gen -name "*.java")

$BT/d8 --min-api 24 --output build/dex $(find build/classes -name "*.class")

cp build/base.apk build/unsigned.apk
cd build
python3 - <<'EOF'
import zipfile
z = zipfile.ZipFile("unsigned.apk", "a", zipfile.ZIP_DEFLATED)
z.write("dex/classes.dex", "classes.dex")
z.close()
EOF
cd ..
$BT/zipalign -f 4 build/unsigned.apk build/aligned.apk
$BT/apksigner sign --ks keystore.jks --ks-pass "pass:$KS_PASS" \
    --key-pass "pass:$KS_PASS" --ks-key-alias walkie \
    --out build/walkietalkie.apk build/aligned.apk
$BT/apksigner verify --verbose build/walkietalkie.apk | head -4
# Versioned deliverable (Stuart, 2026-10-24): the APK name carries
# its revision (e.g. walkietalkie-v1.35.APK) so downloads don't
# collide with the previous version on his phone. Uppercase .APK
# is still required (his phone mishandles lowercase .apk).
VER=$(grep -o 'android:versionName="[^"]*"' AndroidManifest.xml | sed 's/.*="//;s/"//')
# Stuart (2026-10-25): no extra dots in the FILENAME — version dots
# become dashes (the manifest versionName keeps its dots).
VERDASH=$(echo "$VER" | tr '.' '-')
cp build/walkietalkie.apk ~/workspace/goals/alli-walkie-talkie-app/files/walkietalkie-v$VERDASH.APK
echo "BUILT: ~/workspace/goals/alli-walkie-talkie-app/files/walkietalkie-v$VERDASH.APK"
