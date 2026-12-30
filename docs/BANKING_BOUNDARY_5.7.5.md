# Banking boundary — Guardian 5.7.5

Date: 2026-12-14 (Asia/Manila)

## Scope

Yinetsu Guardian remains universal for ordinary applications: installed user apps,
installed system apps, and APKs selected from device storage can all be patched.
Banking, wallet, and money-transfer applications are the one automatic exception.

The boundary is enforced by `BankingAppGuard`, a dependency-free local decision
layer. Android has no system flag that identifies a banking app, so the guard
combines two facts available without a network request:

1. the package identity (known banks/wallets and bank-owned package families);
2. the user-visible app name (known brands, banking phrases, and explicit
   `.bank`, `.banking`, or `.wallet` package roles).

Gaming names are excluded from the generic heuristics, so names such as
`Bank Simulator`, `Pixel Bank Tycoon`, or `Banknotes` are not mistaken for a
financial client.

## Enforcement points

The refusal is not a UI-only badge:

- `PatchEngine` refuses the source APK before disassembly, rebuild, or signing;
- `PatchActivity` marks protected installed apps as `PROTECTED` and shows the
  automatic `BANKING BOUNDARY • PATCH DECLINED` result;
- storage APK selection reads the package from the binary manifest and applies
  the same refusal before a patch service is started;
- `AgentBridge` rejects a handshake from a protected package, including a
  banking app that was patched by an older build;
- `PatchCatalog` removes protected packages from the scanner target list;
- `FloatingMenuService` refuses to open or update a protected target.

## Local coverage found during this revision

The installed app inventory was checked locally. Known protected identities
found there include PayPal, Google Wallet, Opera MiniPay, and Fineasy. They are
now covered without relying on a live online banking-app directory.

## Versions

- Guardian: `5.7.5` (`versionCode 28`)
- Injected engine: `5.4.12-speedfix` (unchanged)

## Verification

- `sh build-apk.sh` — PASS; APK signed and zip-aligned;
- `sh tools/run_banking_guard_test.sh` — `BANKING GUARD OK 24/24`;
- `OPT=-O2 sh tools/run_time_hooks_test.sh` — PASS;
- `sh tools/run_tools_test.sh` — `TOOLS OK 42/42`;
- `sh tools/run_store_test.sh` — `STORE OK 82/82`;
- `sh tools/run_template_test.sh` — `TEMPLATE OK 21/21`;
- `sh tools/run_gmv_test.sh` — `GMV OK 29/29`, `G MATCH OK 996 values`.

APK: `app/build/manual/Yinetsu-Guardian-5.7.5.apk`

SHA-256: `04ad155f3022891266c108cac1f461762d9759bc65e934becf35bd9489d83a29`

Delivery copy: `/sdcard/Download/DSH-Go/Yinetsu-Guardian-5.7.5-banking-guard.apk`
