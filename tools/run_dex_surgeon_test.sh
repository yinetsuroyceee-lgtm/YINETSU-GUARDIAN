#!/bin/sh
# Host regression test for the surgical dex rewriter (DexSurgeon).
#
# Real dex files are built with the real smali tool and rewritten through the
# same reflection surface the phone uses. The test proves:
#   - the hook lands in the rendered launcher class,
#   - the signature lookups are redirected to the spoof,
#   - the ad entry point is taken out,
#   - the payload of an earlier patch is stripped,
#   - an unchanged dex takes the no-change fast path,
#   - a broken input is a contained failure instead of a crash.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-dex-surgeon.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

SMALI_JAR=/usr/share/java/smali.jar
[ -f "$SMALI_JAR" ] || { echo "run_dex_surgeon_test: smali.jar not found" >&2; exit 1; }

PATCH_SRC="$ROOT/app/src/main/java/com/yinetsu/studio/patch"
SOURCES="$PATCH_SRC/DexScanner.java \
         $PATCH_SRC/AdStripper.java \
         $PATCH_SRC/SignatureCallRewriter.java \
         $PATCH_SRC/PlayWallGuard.java \
         $PATCH_SRC/LauncherHook.java \
         $PATCH_SRC/DexSurgeon.java \
         $ROOT/tools/DexSurgeonTest.java"

mkdir -p "$WORK/src1/com/example" "$WORK/src1/com/yinetsu/inject" \
         "$WORK/src2/com/example" "$WORK/src3/com/example" "$WORK/src4/com/unity3d/ads"

cat > "$WORK/src1/com/example/Plain.smali" <<'EOF'
.class public Lcom/example/Plain;
.super Ljava/lang/Object;

.method public hello()V
    .registers 1
    return-void
.end method
EOF

cat > "$WORK/src1/com/yinetsu/inject/Old.smali" <<'EOF'
.class public Lcom/yinetsu/inject/Old;
.super Ljava/lang/Object;

.method public legacy()V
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

cat > "$WORK/src4/com/unity3d/ads/UnityAds.smali" <<'EOF'
.class public Lcom/unity3d/ads/UnityAds;
.super Ljava/lang/Object;

.method public load(Landroid/content/Context;)V
    .registers 2
    return-void
.end method

.method public show()V
    .registers 1
    return-void
.end method
EOF

mkdir -p "$WORK/dex"
java -jar "$SMALI_JAR" assemble "$WORK/src1" -o "$WORK/dex/classes.dex" >/dev/null
java -jar "$SMALI_JAR" assemble "$WORK/src2" -o "$WORK/dex/classes2.dex" >/dev/null
java -jar "$SMALI_JAR" assemble "$WORK/src3" -o "$WORK/dex/classes3.dex" >/dev/null
java -jar "$SMALI_JAR" assemble "$WORK/src4" -o "$WORK/dex/classes4.dex" >/dev/null

"$JAVAC" -source 8 -target 8 -Xlint:-options -d "$WORK" $SOURCES

java -cp "$WORK" DexSurgeonTest "$WORK"
