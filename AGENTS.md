# Unciv agent guide

`DesktopLauncher` starts the shared game in [`UncivGame.create()`](core/src/com/unciv/UncivGame.kt). Shared game code lives under `core/src/com/unciv/`; `android/assets/` holds shared assets, including the Civ IV-style `jsons/BasicSquare/` ruleset.

Gradle includes `core`, `desktop`, `tests`, and `server` by default. Android is optional (`sdk.dir` in `local.properties` or `ANDROID_HOME`); web is opt-in (`-Pweb`).

## Context Pointers

- **Architecture & domain map**: Read [`.agents/map.md`](.agents/map.md) before editing `core/` logic, AI automation, view wrappers, or `android/assets/jsons/BasicSquare/` ruleset files.
- **2D rendering & UI**: Read `~/.gemini/config/skills-catalog/2d-games/SKILL.md` when working on texture atlases, tilemaps, cameras, or Scene2D rendering in `core/src/com/unciv/ui/`.
- **Containers**: Read `~/.gemini/config/skills-catalog/docker-hardening/SKILL.md` when editing `Dockerfile` or `docker-compose.yml`.
- **CI workflows**: Read `~/.gemini/config/skills-catalog/github-actions-ci/SKILL.md` when editing `.github/workflows/`.
- **Browser target**: [Web build setup](web/BUILDING.md) covers pinned TeaVM/gdx-teavm source bootstrapping. Use `./gradlew -Pweb :web:compileKotlin` for compile-only checks; `./dev web -- -PwebCompilerMemory=8192` builds the Pages bundle.

## Verification Commands

- Use `./dev` (`dev.cmd` on Windows); `./dev doctor` checks local prerequisites and `./dev -n <command>` prints the Gradle invocation.
- Use the Gradle wrapper: JVM CI launches it on JDK 21, while compilation selects JDK 25 via Foojay. That toolchain does not raise core's Java 8 bytecode/API target.
- `./dev compile` covers core, desktop, and tests, **not server**; use `./gradlew :server:compileKotlin` for server changes.
- `./dev test` runs `:tests:test`; `./dev test CityTest` matches by substring. Dotted filters pass through unchanged: `./dev test '<fully.qualified.TestClass.method>'` selects one method. Tests run from `android/assets` without an Android SDK.
- **Game tests**: `TestGame` clones `BasicSquare` and starts with one tile and no civilizations. Use `BaseTestRunner` for `Gdx.files` only, `GdxTestRunner` when other GDX state is needed; run new tests in isolation to catch leaked GDX globals.
- `./dev lint` runs Detekt (`.github/workflows/detekt_config/`); `./dev check` bundles compile, tests, and Detekt. JVM CI runs `./gradlew classes` then `./gradlew check` with Android configured.
- `./dev run` launches desktop; `./dev ui` runs the `:tests:fasterUiDev` sandbox. Purity (`yairm210.purity`) is on by default for compilation and tests.

## Architectural Invariants

- **Save data**: For `IsPartOfGameInfoSerialization` types handled by LibGDX reflection, keep zero-arg construction, concrete collections with `String` map keys, `@delegate:Transient` on lazy fields, and rehydration in `setTransients()`. See [save-game invariants](docs/Developers/Saved-games-and-transients.md).
- **Purity & View Boundary**: Preserve `@Pure` and `@Readonly`. For new UI/AI code, prefer reads through `core/src/com/unciv/view/` and mutations through explicit `try*` actions rather than extending legacy raw-state access.
- **Deterministic Parsing**: Parse `Unique` placeholders and text deterministically with character-by-character scanning (e.g. `TranslationExtensions.parsePairs`).
- **Feature Gating**: Gate Civ IV mechanics behind `ModOptions` uniques/flags and `ModConstants` rather than hardcoding ruleset assumptions.
- **Offline & Asset-Only Modding**: Keep `PlatformSpecific.supportsOnlineMultiplayer` as `false` and preserve `ModCompatibility.isAssetOnlyMod` restrictions.
