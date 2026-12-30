# Banking and financial-app boundary — 1.0.0-beta-release

## Enforcement

`PatchEngine.execute()` checks the target package identity and app label immediately after reading the APK manifest. A protected target is rejected with a `PATCH BLOCKED` error before either the payload-update path or the full patch/rebuild path can run. Since NORMAL and SHIZUKU are installation choices after patching, the same engine-level refusal applies to both modes.

The local classifier combines:

- Known package IDs for banks, wallets, and payment services in several regions;
- Known bank-owned package prefixes;
- Conservative package-name markers such as `.bank`, `.banking`, `.wallet`, `.finance`, `.financial`, `.creditunion`, and `.microfinance`;
- Known app labels and generic financial labels such as bank, banking, wallet, mobile money, money transfer, credit union, and financial services.

When the installed package label is unavailable, the selected target display name is used as a secondary signal.

## Limitations

Android does not provide a universal system flag that identifies every banking app. Package names and labels can be changed, newly released apps may not be catalogued, and some financial apps use generic names. Therefore this offline protection is best-effort and must not be advertised as guaranteed 100% worldwide coverage. A maintained remote denylist and ongoing regional validation would improve coverage, but even those cannot prove perfect detection.

## Verification

- `sh tools/run_banking_guard_test.sh` — PASS (`BANKING CLASSIFIER OK 23/23`).
- Full Android Gradle build — NOT VERIFIED in this environment because the Gradle 8.9 distribution could not be downloaded (network unavailable).
