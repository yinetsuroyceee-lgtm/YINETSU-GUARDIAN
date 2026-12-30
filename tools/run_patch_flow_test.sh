#!/bin/sh
# Host regression test for the fast patch flow.
#
# A real multi dex package is built with the real smali and baksmali tools:
#   classes.dex   plain classes, nothing has to change
#   classes2.dex  the launcher activity, it has to be hooked
#   classes3.dex  a class that asks the package manager for its own signature
#
# The test then checks that only the two dex files that change are rebuilt and
# that the signature lookups really are redirected to the spoof.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-patch-flow.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

SMALI_JAR=/usr/share/java/smali.jar
BAKSMALI_JAR=/usr/share/java/baksmali.jar
[ -f "$SMALI_JAR" ] || { echo "run_patch_flow_test: smali.jar not found" >&2; exit 1; }
[ -f "$BAKSMALI_JAR" ] || { echo "run_patch_flow_test: baksmali.jar not found" >&2; exit 1; }

mkdir -p "$WORK/src1/com/example" "$WORK/src2/com/example" "$WORK/src3/com/example"

cat > "$WORK/src1/com/example/Plain.smali" <<'EOF'
.class public Lcom/example/Plain;
.super Ljava/lang/Object;

.method public hello()V
    .registers 1
    return-void
.end method
EOF

cat > "$WORK/src2/com/example/Launcher.smali" <<'EOF'
.class public Lcom/example/Launcher;
.super Landroid/app/Activity;

.method protected onCreate(Landroid/os/Bundle;)V
    .registers 3
    invoke-super {p0, p1}, Landroid/app/Activity;->onCreate(Landroid/os/Bundle;)V
    invoke-virtual {p0}, Landroid/app/Activity;->getPackageManager()Landroid/content/pm/PackageManager;
    move-result-object v0
    invoke-virtual {v0, p1, v1}, Landroid/content/pm/PackageManager;->getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;
    return-void
.end method
EOF

cat > "$WORK/src3/com/example/Checker.smali" <<'EOF'
.class public Lcom/example/Checker;
.super Ljava/lang/Object;

.method public who(Landroid/content/pm/PackageManager;Ljava/lang/String;)Ljava/lang/String;
    .registers 3
    invoke-virtual {p1, p2}, Landroid/content/pm/PackageManager;->getInstallerPackageName(Ljava/lang/String;)Ljava/lang/String;
    move-result-object v0
    return-object v0
.end method
EOF

java -jar "$SMALI_JAR" assemble "$WORK/src1" -o "$WORK/dex/classes.dex" >/dev/null 2>&1 || {
    mkdir -p "$WORK/dex"
    java -jar "$SMALI_JAR" assemble "$WORK/src1" -o "$WORK/dex/classes.dex" >/dev/null
}
java -jar "$SMALI_JAR" assemble "$WORK/src2" -o "$WORK/dex/classes2.dex" >/dev/null
java -jar "$SMALI_JAR" assemble "$WORK/src3" -o "$WORK/dex/classes3.dex" >/dev/null

mkdir -p "$WORK/smali"
java -jar "$BAKSMALI_JAR" d "$WORK/dex/classes2.dex" -o "$WORK/smali/classes2" >/dev/null
java -jar "$BAKSMALI_JAR" d "$WORK/dex/classes3.dex" -o "$WORK/smali/classes3" >/dev/null

"$JAVAC" -source 8 -target 8 -Xlint:-options \
    -d "$WORK" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/DexScanner.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/AdStripper.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/SignatureCallRewriter.java" \
    "$ROOT/tools/PatchFlowTest.java"

java -cp "$WORK" PatchFlowTest "$WORK"

# ---- the rewritten dex files still build --------------------------------
java -jar "$SMALI_JAR" assemble "$WORK/smali/classes2" -o "$WORK/new-classes2.dex" >/dev/null
java -jar "$SMALI_JAR" assemble "$WORK/smali/classes3" -o "$WORK/new-classes3.dex" >/dev/null
[ -s "$WORK/new-classes2.dex" ] || { echo "the rebuilt dex is empty" >&2; exit 1; }
[ -s "$WORK/new-classes3.dex" ] || { echo "the rebuilt dex is empty" >&2; exit 1; }
echo "REBUILD OK (both rebuilt dex files assembled)"
