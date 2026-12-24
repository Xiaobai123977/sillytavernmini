# Third-Party Licenses & Attributions

STmini Android itself is licensed under the **GNU Affero General Public License v3.0 (AGPL-3.0)** — see [LICENSE](LICENSE), matching upstream SillyTavern.

## Bundled Assets

### Noto Serif SC (Subset)
- **File**: `app/src/main/res/font/stmini_serif_regular.ttf` (static Regular subset derived from Google Noto Serif SC)
- **License**: **SIL Open Font License 1.1 (OFL-1.1)**
- **Copyright**: Copyright © Google / Adobe (Source Han Serif / Noto Serif CJK)
- **Note**: Subsetted to GB2312-80 common Simplified Chinese characters, ASCII, Latin, and CJK punctuation for mobile APK size efficiency.

## Runtime & Core Dependencies

- **Kotlin Standard Library & Kotlinx Coroutines / Serialization** — Apache License 2.0
- **AndroidX / Jetpack Compose / Material 3 / Navigation / Activity / Lifecycle** — Apache License 2.0
- **OkHttp / Okio** — Apache License 2.0

## Ecosystem Compatibility References

STmini Android is an independent native Kotlin/Android implementation designed for protocol and asset compatibility with:
- **SillyTavern** (AGPL-3.0)
- **Character Card V2 / V3 & BYAF Specifications**
- **JS-Slash-Runner (Tavern Helper)**, **LittleWhiteBox (小白X)**, **ST-BaiBai-Image (柏宝绘)**, and **BASS**
