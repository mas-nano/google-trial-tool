#!/usr/bin/env bash
# build-module-apk.sh — build module.apk (BillingClient + BillingBridge)
#
# frida-auto-trial.js loads this APK at runtime via DexClassLoader from
# /data/local/tmp/module.apk. It only has to be a zip containing classes.dex —
# it is never installed.
#
# It holds two things:
#   * com.android.billingclient.*        the Play Billing library
#   * com.frida.module.BillingBridge     the flow, in Java (see below)
#
# The bridge is Java on purpose: BillingClient fires its listeners on its own
# executor thread, and calling a Frida-registered proxy from there segfaults the
# process. Frida only loads the dex and calls BillingBridge.run(...).
#
# Usage:
#   ./build-module-apk.sh              # -> ./module.apk
#   ./build-module-apk.sh 7.1.1 out.apk
#
# Requires: curl, unzip, zip, javac (JDK 17+), Android build-tools (d8, dexdump).
#
# Billing version matters: the bridge calls the no-arg
#   BillingClient.Builder.enablePendingPurchases()
# which was removed in 8.0.0, so 7.1.1 is the newest version that compiles.

set -euo pipefail

BILLING_VERSION="${1:-7.1.1}"
OUT_APK="${2:-module.apk}"
GROUP_PATH="com/android/billingclient/billing"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
OUT_APK="$SCRIPT_DIR/$OUT_APK"

die() { echo "error: $*" >&2; exit 1; }
log() { echo "==> $*"; }

find_sdk() {
    if [[ -n "${ANDROID_HOME:-}" && -d "$ANDROID_HOME" ]]; then echo "$ANDROID_HOME"; return; fi
    if [[ -n "${ANDROID_SDK_ROOT:-}" && -d "$ANDROID_SDK_ROOT" ]]; then echo "$ANDROID_SDK_ROOT"; return; fi
    for c in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk" "/usr/local/share/android-sdk"; do
        [[ -d "$c" ]] && { echo "$c"; return; }
    done
    die "Android SDK not found. Set ANDROID_HOME."
}

find_d8() {
    local sdk="$1" v
    for v in $(ls -1 "$sdk/build-tools" 2>/dev/null | sort -rV); do
        [[ -x "$sdk/build-tools/$v/d8" ]] && { echo "$sdk/build-tools/$v/d8"; return; }
    done
    die "d8 not found in $sdk/build-tools. Install build-tools via sdkmanager."
}

find_android_jar() {
    local sdk="$1" v
    for v in $(ls -1 "$sdk/platforms" 2>/dev/null | sort -rV); do
        [[ -f "$sdk/platforms/$v/android.jar" ]] && { echo "$sdk/platforms/$v/android.jar"; return; }
    done
    die "android.jar not found in $sdk/platforms. Install a platform via sdkmanager."
}

SDK="$(find_sdk)"
D8="$(find_d8 "$SDK")"
ANDROID_JAR="$(find_android_jar "$SDK")"
command -v javac >/dev/null 2>&1 || die "javac not found (install a JDK 17+)"
log "SDK:   $SDK"
log "d8:    $D8"
log "jar:   $ANDROID_JAR"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

AAR_URL="https://dl.google.com/dl/android/maven2/${GROUP_PATH}/${BILLING_VERSION}/billing-${BILLING_VERSION}.aar"
log "Downloading billing-${BILLING_VERSION}.aar"
curl -fsSL -o "$WORK/billing.aar" "$AAR_URL" || die "download failed: $AAR_URL"

log "Extracting classes.jar"
unzip -o -q "$WORK/billing.aar" classes.jar -d "$WORK"

log "Compiling BillingBridge"
mkdir -p "$WORK/classes"
javac --release 8 \
    -cp "$WORK/classes.jar:$ANDROID_JAR" \
    -d "$WORK/classes" \
    "$SCRIPT_DIR/module-src/com/frida/module/BillingBridge.java" \
    || die "javac failed"
(cd "$WORK/classes" && zip -q -r "$WORK/bridge.jar" .)

log "Dexing with d8 (min-api 21)"
mkdir -p "$WORK/dex"
"$D8" --min-api 21 --lib "$ANDROID_JAR" --output "$WORK/dex" \
    "$WORK/classes.jar" "$WORK/bridge.jar" 2>&1 | grep -vE "^Info|^Warning|EnclosingMethod" | tail -3

[[ -f "$WORK/dex/classes.dex" ]] || die "d8 produced no classes.dex"

log "Packaging $OUT_APK"
rm -f "$OUT_APK"
(cd "$WORK/dex" && zip -q -X "$OUT_APK" classes.dex)

log "Verifying classes in dex"
DEXDUMP="$(dirname "$D8")/dexdump"
if [[ -x "$DEXDUMP" ]]; then
    CLASSES="$("$DEXDUMP" "$WORK/dex/classes.dex" 2>/dev/null | grep "Class descriptor")"
else
    # strings is a poor substitute: dex uleb128 length prefixes leak into output
    CLASSES="$(strings "$WORK/dex/classes.dex")"
fi
for cls in \
    "Lcom/android/billingclient/api/BillingClient;" \
    "Lcom/android/billingclient/api/QueryProductDetailsParams;" \
    "Lcom/android/billingclient/api/BillingFlowParams;" \
    'Lcom/android/billingclient/api/ProductDetails$SubscriptionOfferDetails;' \
    'Lcom/frida/module/BillingBridge;'
do
    grep -qF -- "$cls" <<<"$CLASSES" || die "missing $cls"
    echo "    ok $cls"
done

log "Built: $OUT_APK ($(du -h "$OUT_APK" | cut -f1))"
echo
echo "Push to device:"
echo "  adb -s <DEVICE> push \"$OUT_APK\" /data/local/tmp/module.apk"
