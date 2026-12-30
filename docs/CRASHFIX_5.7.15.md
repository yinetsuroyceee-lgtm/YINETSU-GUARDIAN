# Yinetsu Guardian 5.7.15 — crash fix (StackOverflowError)

**Version:** 5.7.15 / versionCode 38
**Replaces:** 5.7.14 / versionCode 37 (crashed on launch)
**Engine:** 5.4.12-speedfix (unchanged — already patched games keep working)

---

## 1. What the logcat showed

The 5.7.14 APK was installed at `2026-12-15 03:59:49` and the app died four
times in the first twenty seconds:

```
12-15 04:00:03.978 E/AndroidRuntime(13981): FATAL EXCEPTION: main
12-15 04:00:03.978 E/AndroidRuntime(13981): Process: zenx.yinetsu.guardian, PID: 13981
12-15 04:00:03.978 E/AndroidRuntime(13981): java.lang.StackOverflowError: stack size 8188KB
12-15 04:00:03.978 E/AndroidRuntime(13981):     at android.view.ViewGroup.resetResolvedLayoutDirection(ViewGroup.java:7924)
12-15 04:00:03.978 E/AndroidRuntime(13981):     at android.view.ViewGroup.resetResolvedLayoutDirection(ViewGroup.java:7926)
12-15 04:00:03.978 E/AndroidRuntime(13981):     at android.view.ViewGroup.resetResolvedLayoutDirection(ViewGroup.java:7926)
... (the same frame about 120000 times)
```

| time | pid | what died |
|---|---|---|
| 04:00:03 | 13981 | `FloatingMenuService` (service start) |
| 04:00:07 | 4389 | service restart |
| 04:00:13 | 6780 | `com.yinetsu.studio.MainActivity` |
| 04:00:18 | 8259 | `FloatingMenuService` again |

`resetResolvedLayoutDirection` walks the children of a `ViewGroup`. A frame that
calls the very same method means the tree contains a **cycle**: a view that is
its own descendant. The recursion never ends, the stack of the main thread
(8188 KB) is gone, and the process is killed. The crash was in the **new RANGE
FROM/TO block** of the MEMORY tab.

## 2. Root cause

`app/src/main/java/com/yinetsu/studio/FloatingMenuService.java`, the row that
carries the `RANGE: OFF` switch:

```java
LinearLayout rangeToggleRow=new LinearLayout(this);
rangeToggleRow.setGravity(Gravity.CENTER_VERTICAL);
rangeToggleRow.addView(rangeToggle,new LinearLayout.LayoutParams(-2,-2));
LinearLayout.LayoutParams rangeToggleP=new LinearLayout.LayoutParams(-1,-2);
rangeToggleP.topMargin=dp(6);
rangeToggleRow.addView(rangeToggleRow,rangeToggleP);   // <-- the row added ITSELF
inputCard.addView(rangeToggleRow,new LinearLayout.LayoutParams(-1,-2));
```

`rangeToggleRow.addView(rangeToggleRow, ...)` puts the row inside itself. The
row is a child of the card, so the card → row → row → row → … chain never ends.

The line was meant to give the row a top margin inside the card, so the fix
adds the row to the card with that margin:

```java
LinearLayout.LayoutParams rangeToggleP=new LinearLayout.LayoutParams(-1,-2);
rangeToggleP.topMargin=dp(6);
// NOTE: the row goes into the card. Adding the row to itself would make
// a cyclic view tree and kill the panel with a StackOverflowError the
// moment the layout resolves the direction of its children.
inputCard.addView(rangeToggleRow,rangeToggleP);
```

## 3. The regression test that now guards it

`tools/ViewCycleTest.java` + `tools/run_view_cycle_test.sh` read every source
file of the app and refuse:

1. a container that is added to itself (`row.addView(row)`),
2. two containers that hold each other (`a.addView(b)` and `b.addView(a)`),
3. a child that is added twice to the same parent inside the same block
   (the `if / else` branches of the panel are allowed, they are alternatives).

The negative test proves the guard works: the bug was put back into a copy of
the sources and the test caught it.

```
$ java ViewCycleTest /tmp/vccheck/java
  FAIL  no container holds itself  ->  FloatingMenuService.java:2578  rangeToggleRow.addView(rangeToggleRow)
  FAIL  two containers hold each other  ->  FloatingMenuService.java:2578  rangeToggleRow <-> rangeToggleRow
VIEW CYCLE TEST FAILED (2 of 5 checks)
exit=1
```

## 4. Verification before the build

| suite | result |
|---|---|
| view cycle (new) | PASS |
| group refine | 44/44 |
| launcher hook | 19/19 |
| axml patch | 30/30 |
| dex scanner | 13/13 |
| apk packer | 13/13 |
| dex pool | 40/40 |
| patch failure | 21/21 |
| patch flow | 10/10 |
| banking guard | 24/24 |
| play wall | 31/31 |
| playstore spoof | 29/29 |
| payload assembly | 10/10 |

`aapt2 dump badging` → `versionCode='38' versionName='5.7.15'`
`apksigner verify` → SHA-256 `81ecbee6…8b898b5` (the same signer, so it
upgrades 5.7.13 and 5.7.14 in place).

APK: `app/build/manual/Yinetsu-Guardian-5.7.15.apk`
SHA-256 `cc7ebe0301ddfeb937c57b312bc32bde268da01bfb53adeed054100de9cba989`
