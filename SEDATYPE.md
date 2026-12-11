# صدای من (SedaType) — HeliBoard fork

Fork of [HeliBoard](https://github.com/HeliBorg/HeliBoard) (GPL-3.0, based on AOSP keyboard)
by TipsTopNetwork. Upstream credit and license are preserved; see `LICENSE`.

## Stages
1. Fork + healthy installable build on Armin's phone (pissarro, Android 13).
2. Persian feel: HeliBoard Persian layout + bundled Persian dictionary
   (`main_fa_ir__experimental.dict` from the official aosp-dictionaries repo,
   fetched in CI with a pinned SHA-256 and bundled into the APK),
   Latin digits everywhere (number row + symbol panel, display and typing),
   flat Gboard-style skin with TipsTopNetwork brand tokens
   (dark `#0B1220/#131C2E/#E8EEF7/#8CA3BF/#2196F3`,
   light `#F6F8FB/#FFFFFF/#0E1A2B/#5B718C/#2196F3`),
   ice-blue double-peak launcher icon, SedaType Control Center skeleton.
3. Voice layer: tinyasr live + Shenava final pass + voting + Persian lock +
   whisper + 10-item clipboard + word deletion.

Package: `ir.tipstopnetwork.sedatype.heli` (installs beside the old keyboard).
Build: GitHub Actions `build-sedatype.yml` → rolling `latest` release
(`app-debug.apk` + `version.json`).
