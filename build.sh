#!/bin/bash
# AlliWalkieTalkie spike build — same no-Gradle pipeline as btsignal/namsandwich.
set -e
export JAVA_HOME=~/jdk
export PATH=~/jdk/bin:$PATH
SDK=~/android-sdk
BT=$SDK/build-tools/37.0.0
echo "== pipeline: $BT | zipalign -P 16 -f 4 | dex zip timestamp fixed 1980-01-01 (Decision 4 pass) =="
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
# Fixed ZipInfo timestamp (zip epoch) -- Decision 4: zipfile's default
# stamps the dex file's mtime, which differs between any two builds.
ZIP_EPOCH = (1980, 1, 1, 0, 0, 0)
data = open("dex/classes.dex", "rb").read()
info = zipfile.ZipInfo("classes.dex", date_time=ZIP_EPOCH)
info.compress_type = zipfile.ZIP_DEFLATED
z = zipfile.ZipFile("unsigned.apk", "a")
z.writestr(info, data)
z.close()
EOF
cd ..
$BT/zipalign -P 16 -f 4 build/unsigned.apk build/aligned.apk
# Audit fix #5 (v1.0.3): signing passwords come from the
# environment, never from this file — and each line signs with
# its OWN key. Public (PERSONAL=false) uses keystore-public.jks
# (alias walkie-public, password in WALKIE_PUBLIC_KS_PASS);
# personal uses keystore.jks (alias walkie, WALKIE_KS_PASS).
if grep -q "boolean PERSONAL = false" src/com/stuart/walkietalkie/BuildFlag.java 2>/dev/null; then
    KS=keystore-public.jks; KS_ALIAS=walkie-public
    : "${WALKIE_PUBLIC_KS_PASS:?Set WALKIE_PUBLIC_KS_PASS to the public keystore password}"
    KS_PASS="$WALKIE_PUBLIC_KS_PASS"
else
    KS=keystore.jks; KS_ALIAS=walkie
    : "${WALKIE_KS_PASS:?Set WALKIE_KS_PASS to the personal keystore password}"
    KS_PASS="$WALKIE_KS_PASS"
fi
$BT/apksigner sign --ks "$KS" --ks-pass "pass:$KS_PASS" \
    --key-pass "pass:$KS_PASS" --ks-key-alias "$KS_ALIAS" \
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
