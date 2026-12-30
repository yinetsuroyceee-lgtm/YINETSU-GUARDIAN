#!/bin/sh
# Host regression test for the dex scanner.
#
# The sample dex files are built with the real smali tool, so the scanner is
# tested against real dex files and not against a mock.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-dex-scanner.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

SMALI_JAR=/usr/share/java/smali.jar
[ -f "$SMALI_JAR" ] || { echo "run_dex_scanner_test: smali.jar not found" >&2; exit 1; }

# ---- the sample dex: a launcher that asks the package manager who it is ---
mkdir -p "$WORK/sample/com/example" "$WORK/plain/com/other" "$WORK/pairip/com/pairip/vmencryption"
cat > "$WORK/sample/com/example/Launcher.smali" <<'EOF'
.class public Lcom/example/Launcher;
.super Ljava/lang/Object;

.method public check(Landroid/content/pm/PackageManager;Ljava/lang/String;)V
    .registers 4
    invoke-virtual {p1, p2, p3}, Landroid/content/pm/PackageManager;->getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;
    move-result-object v0
    invoke-virtual {p1, p2}, Landroid/content/pm/PackageManager;->getInstallerPackageName(Ljava/lang/String;)Ljava/lang/String;
    move-result-object v1
    invoke-virtual {p1, p2, p3}, Landroid/content/pm/PackageManager;->getApplicationInfo(Ljava/lang/String;I)Landroid/content/pm/ApplicationInfo;
    return-void
.end method
EOF
cat > "$WORK/sample/com/example/Plain.smali" <<'EOF'
.class public Lcom/example/Plain;
.super Ljava/lang/Object;

.method public hello()V
    .registers 1
    return-void
.end method
EOF
cat > "$WORK/plain/com/other/Simple.smali" <<'EOF'
.class public Lcom/other/Simple;
.super Ljava/lang/Object;

.method public hello()V
    .registers 1
    return-void
.end method
EOF
cat > "$WORK/pairip/com/pairip/vmencryption/KeyImportActivity.smali" <<'EOF'
.class public Lcom/pairip/vmencryption/KeyImportActivity;
.super Landroid/app/Activity;
EOF

java -jar "$SMALI_JAR" assemble "$WORK/sample" -o "$WORK/sample.dex" >/dev/null
java -jar "$SMALI_JAR" assemble "$WORK/plain" -o "$WORK/plain.dex" >/dev/null
java -jar "$SMALI_JAR" assemble "$WORK/pairip" -o "$WORK/pairip-only.dex" >/dev/null

"$JAVAC" -source 8 -target 8 -Xlint:-options \
    -d "$WORK" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/DexScanner.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/AdStripper.java" \
    "$ROOT/tools/DexScannerTest.java"

PAYLOAD_DEX="$ROOT/payload/build/dex/classes.dex"
java -cp "$WORK" DexScannerTest "$WORK/sample.dex" "$WORK/plain.dex" "$PAYLOAD_DEX" "$WORK/pairip-only.dex"
