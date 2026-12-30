#!/bin/sh
# Host regression test for the universal assemble salvage (DexSurgeon.salvage).
#
# The universal patcher used to die with "Rebuild Failed • IOException •
# smali failed" the moment ONE class of a disassembled dex refused to
# assemble again. The test rebuilds that exact situation with the real
# smali/baksmali tools and proves:
#   - the salvage rebuilds the dex anyway,
#   - every good class is swapped in, its rewrite survives,
#   - the broken class keeps its original code,
#   - the merge-only mode (no original dex) works,
#   - empty and missing inputs are contained failures.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-dex-salvage.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

SMALI_JAR=/usr/share/java/smali.jar
BAKSMALI_JAR=/usr/share/java/baksmali.jar
[ -f "$SMALI_JAR" ] || { echo "run_dex_salvage_test: smali.jar not found" >&2; exit 1; }
[ -f "$BAKSMALI_JAR" ] || { echo "run_dex_salvage_test: baksmali.jar not found" >&2; exit 1; }

PATCH_SRC="$ROOT/app/src/main/java/com/yinetsu/studio/patch"
SOURCES="$PATCH_SRC/DexScanner.java \
         $PATCH_SRC/AdStripper.java \
         $PATCH_SRC/SignatureCallRewriter.java \
         $PATCH_SRC/PlayWallGuard.java \
         $PATCH_SRC/LauncherHook.java \
         $PATCH_SRC/DexSurgeon.java \
         $ROOT/tools/DexSalvageTest.java"

mkdir -p "$WORK/src/com/example" "$WORK/dex"

# Seven good classes and one that will not survive the round trip.
for index in 1 2 3 4 5 6 7; do
    cat > "$WORK/src/com/example/Good$index.smali" <<EOF
.class public Lcom/example/Good$index;
.super Ljava/lang/Object;

.method public constructor <init>()V
    .registers 1
    invoke-direct {p0}, Ljava/lang/Object;-><init>()V
    return-void
.end method

.method public mark()Ljava/lang/String;
    .registers 2
    const-string v0, "good-$index-original"
    return-object v0
.end method
EOF
done

cat > "$WORK/src/com/example/Bad.smali" <<'EOF'
.class public Lcom/example/Bad;
.super Ljava/lang/Object;

.method public mark()Ljava/lang/String;
    .registers 2
    const-string v0, "bad-original"
    return-object v0
.end method
EOF

java -jar "$SMALI_JAR" assemble "$WORK/src" -o "$WORK/dex/classes.dex" >/dev/null

# Disassemble with the real baksmali: the tree the engine works on.
mkdir -p "$WORK/smali/classes"
java -jar "$BAKSMALI_JAR" d "$WORK/dex/classes.dex" -o "$WORK/smali/classes" >/dev/null

# One rewrite (a new method, what SmaliPass would write) ...
printf '\n.method public extra()V\n    .registers 1\n    return-void\n.end method\n' \
    >> "$WORK/smali/classes/com/example/Good1.smali"
# ... and one class the assembler refuses: a register far out of range.
cat > "$WORK/smali/classes/com/example/Bad.smali" <<'EOF'
.class public Lcom/example/Bad;
.super Ljava/lang/Object;

.method public mark()Ljava/lang/String;
    .registers 1
    invoke-virtual {v99}, Ljava/lang/Object;->toString()Ljava/lang/String;
    move-result-object v0
    return-object v0
.end method
EOF

# The full assemble has to fail: that is the situation the salvage exists for.
# The smali tool reports its errors on stderr and exits 0 — the failure is the
# dex that never appears, which is exactly what the engine sees.
java -jar "$SMALI_JAR" assemble "$WORK/smali/classes" \
    -o "$WORK/should-fail.dex" >/dev/null 2>&1 || true
if [ -f "$WORK/should-fail.dex" ]; then
    echo "run_dex_salvage_test: the corrupted tree unexpectedly assembled" >&2
    exit 1
fi

"$JAVAC" -source 8 -target 8 -Xlint:-options -d "$WORK" $SOURCES

java -cp "$WORK" DexSalvageTest "$WORK"
