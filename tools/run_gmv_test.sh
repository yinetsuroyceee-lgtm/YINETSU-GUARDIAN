#!/bin/sh
# Host test for the typed value decoder (tools/GmvTest.java).
#
# The sdcard mount cannot execute a binary, so everything is built and run
# inside /tmp. The C cross check compares the Java output with the output of
# the C library, because the engine prints its values with snprintf("%g").
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=/tmp/ymv-gmv
rm -rf "$WORK"
mkdir -p "$WORK/com/yinetsu/studio/ui"

cp "$ROOT/app/src/main/java/com/yinetsu/studio/ui/GgMemValues.java" "$WORK/com/yinetsu/studio/ui/"
cp "$ROOT/tools/GmvTest.java" "$WORK/"

cd "$WORK"
cat > cfmt.c <<'C'
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
int main(void){
  for(int i=0;i<500;i++){
    unsigned u=((unsigned)rand()<<16)^(unsigned)rand();
    float f; memcpy(&f,&u,4);
    if(f!=f || f==0.0f) continue;
    printf("f\t%u\t%.9g\n", u, (double)f);
  }
  for(int i=0;i<500;i++){
    unsigned long long u=((unsigned long long)rand()<<33)^((unsigned long long)rand()<<11)^(unsigned long long)rand();
    double d; memcpy(&d,&u,8);
    if(d!=d || d==0.0) continue;
    printf("d\t%llu\t%.17g\n", (unsigned long long)u, d);
  }
  return 0;
}
C
cat > Ccmp.java <<'JAVA'
import com.yinetsu.studio.ui.GgMemValues;
import java.nio.file.*;
import java.util.*;
public class Ccmp {
  public static void main(String[] a) throws Exception {
    List<String> c = Files.readAllLines(Paths.get("c_out.txt"));
    int bad=0, n=0;
    for (String line : c) {
      String[] parts = line.split("\t");
      String expected = parts[2];
      double value; int p;
      if (parts[0].equals("f")) { value = Float.intBitsToFloat((int)Long.parseLong(parts[1])); p = 9; }
      else { value = Double.longBitsToDouble(Long.parseUnsignedLong(parts[1])); p = 17; }
      String got = GgMemValues.formatG(value, p);
      n++;
      if (!got.equals(expected)) {
        bad++;
        if (bad<10) System.out.println("DIFF C=[" + expected + "] Java=[" + got + "]");
      }
    }
    System.out.println(bad==0 ? "G MATCH OK " + n + " values" : "G MATCH FAILED " + bad + "/" + n);
    if (bad>0) System.exit(1);
  }
}
JAVA

gcc -O2 -o cfmt cfmt.c
./cfmt > c_out.txt
javac -source 8 -target 8 -nowarn -cp . com/yinetsu/studio/ui/GgMemValues.java GmvTest.java Ccmp.java 2>&1 \
  | grep -v "bootstrap class path\|source value 8\|target value 8\|deprecat" || true
java GmvTest
java Ccmp
echo "GMV SUITE OK"
