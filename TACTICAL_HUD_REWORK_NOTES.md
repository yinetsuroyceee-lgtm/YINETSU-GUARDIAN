# Yinetsu Guardian — Tactical HUD Rework

## Main interface
- Replaced the earlier Command Deck composition with a dark, blue/cyan Tactical HUD.
- Hero panel places the animated YG emblem beside live Overlay and Storage diagnostics.
- Added a subtle animated grid/scan sweep inside the hero panel.
- Added an orbital ring and breathing scale animation to the YG emblem.
- Replaced the separate START/STOP text button with one draggable control: slide the core right to start Guardian and slide it left to stop Guardian. Gestures that do not pass the commit threshold return to the current state.
- Added a fixed five-item bottom navigation bar.
  - HOME returns to the top of the launcher.
  - PATCHER opens the APK patcher.
  - FILES opens the patcher's Storage tab.
  - TOOLS and SETTINGS open the matching floating Guardian tabs.
- Replaced the small About footer with a creator-profile card. Existing creator details and social links remain available.
- No Community / More placeholder section was added.

## About artwork
- Added a pulsing lightning showcase frame labelled for Zenitsu.
- The frame currently contains animated lightning treatment and an explicit artwork slot; it does **not** contain a depiction of Zenitsu. The supplied project did not include a suitable character-art asset. The frame is ready to host original or otherwise authorized character artwork.
- The YG emblem is animated in the main hero and About card.

## Integration
- `MainActivity.java`: Tactical HUD, animated YG emblem, right-to-start / left-to-stop drag control, bottom navigation, About showcase.
- `PatchActivity.java`: accepts an `initial_tab` intent extra so FILES can open directly on STORAGE and the workspace card can open WORKSPACE.
- `FloatingMenuService.java`: accepts `yinetsu_open_tab` so TOOLS and SETTINGS navigation opens the requested overlay tab.
- `UiTheme.java`: documentation updated for the Tactical HUD's first-launch dark default.
- Package/application ID remains `zenx.yinetsu.guardian`.

## Verification
- Source-level delimiter checks passed for the edited Java files.
- ZIP integrity is checked after packaging.
- Android compilation could not be completed in this environment: the project wrapper requires Gradle 8.9, but the environment cannot resolve `services.gradle.org`; no local Android SDK platform/build-tools were available. Build status is therefore **unverified**, not a successful build claim.
