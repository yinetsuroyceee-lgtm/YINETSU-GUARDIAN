# Yinetsu Guardian 1.0.0-beta-release

Changes in this update:
- Set Android versionName to `1.0.0-beta-release` and versionCode to `1` for the first public beta baseline.
- Removed the installation-mode status text row below the Patcher header; the NORMAL/SHIZUKU selector remains.
- Enforced the banking/financial-app guard at the central PatchEngine execution boundary, before payload-update and full-patch paths.
- Used the selected target display name when an installed application label is unavailable.
- Expanded conservative offline package-name and app-label checks for bank, banking, wallet, finance, credit-union, and microfinance identifiers.

Limitations:
Android does not provide a universal banking-app flag. This offline classifier cannot guarantee detection of every financial app worldwide, especially newly released or ambiguously named apps. Keep a maintained denylist and test regional app catalogs before claiming global coverage.
