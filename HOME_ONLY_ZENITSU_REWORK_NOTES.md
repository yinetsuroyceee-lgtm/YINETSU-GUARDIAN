# Home-only navigation and animated Zenitsu showcase

## Current changes retained
- Main app bottom navigation contains only one centered HOME destination. PATCHER, FILES, TOOLS, and SETTINGS are not shown as bottom tabs.
- Existing Home entry points remain available (Open Patcher, workspace shortcut, Guardian floating-control slider, About Yinetsu).
- About Yinetsu keeps creator details and YouTube/Discord links.

## Animated character update
- Replaced the previous hand-drawn placeholder character with an animated GIF artwork depicting Zenitsu Agatsuma from Demon Slayer.
- The animation is bundled locally at `app/src/main/assets/zenitsu_about.gif`; it does not require network access.
- The About artwork area uses `android.graphics.Movie` to play the GIF, avoiding new third-party dependencies and supporting the project's minSdk 23.
- Increased the character showcase height slightly to give the artwork more room.
- Animation playback is active only while the About view is attached; it stops invalidating after detachment.

## Validation
- Source archive extracted and edited from the latest supplied `YINETSU_GUARDIAN_HOME_ONLY_ZENITSU_REWORK.zip`.
- GIF asset validated as a 16-frame looping GIF.
- ZIP integrity will be checked after packaging.
- Android Gradle compilation remains unverified in this environment because Gradle 8.9 is not cached and the Gradle distribution host is unreachable.
