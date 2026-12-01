# AGENTS.md — Unciv (Civ IV BasicSquare Engine)

Kotlin + LibGDX 4X strategy engine targeting JDK 25 via Gradle (`core`, `desktop`, `tests`, `server`; `android` when `ANDROID_HOME` is set; `web` with `-Pweb`).

## Context Pointers

- **Architecture & domain map**: Read [`.agents/map.md`](.agents/map.md) before editing `core/` logic, AI automation, view wrappers, or `android/assets/jsons/BasicSquare/` ruleset files.
- **2D rendering & UI**: Read `~/.gemini/config/skills-catalog/2d-games/SKILL.md` when working on texture atlases, tilemaps, cameras, or Scene2D rendering in `core/src/com/unciv/ui/`.
- **Containers**: Read `~/.gemini/config/skills-catalog/docker-hardening/SKILL.md` when editing `Dockerfile` or `docker-compose.yml`.
- **CI workflows**: Read `~/.gemini/config/skills-catalog/github-actions-ci/SKILL.md` when editing `.github/workflows/`.

## Verification Commands

Use `./dev` on Linux or `dev` (`dev.cmd`) on Windows (backed by `build.py`), or `./gradlew` directly:

- **Unified CLI**: `./dev` (interactive menu in TTY, cheat-sheet otherwise), `./dev doctor`, `./dev run`, `./dev ui`, `./dev compile`, `./dev test [filter]`, `./dev lint`, `./dev check`, `./dev dist`, `./dev web`, `./dev android`
- **Compile check**: `./dev compile` (or `./gradlew :core:compileKotlin :desktop:compileKotlin :tests:compileTestKotlin`)
- **Targeted unit tests**: `./dev test <TestClass>` (or `./gradlew :tests:test --tests "com.unciv.<package>.<TestClass>"`)
- **Full test suite**: `./dev test` (or `./gradlew :tests:test`)
- **Static analysis**: `./dev lint` (or `./gradlew detekt`, config in `.github/workflows/detekt_config/`)

The Purity compiler plugin (`yairm210.purity`) runs automatically on `compile`, `test`, `check`, and `run` tasks.

## Architectural Invariants

- **Serialization (`IsPartOfGameInfoSerialization`)**: Provide zero-arg constructors, use concrete collection types (`ArrayList`, `HashMap`) on serialized fields, mark `by lazy` properties with `@delegate:Transient`, and restore transient back-references (`civInfo`, `city`, `ruleset`) in `setTransients()`.
- **Purity & View Boundary**: Preserve `@Pure` and `@Readonly` contracts. Route UI and AI reads through `core/src/com/unciv/view/` wrappers and perform state changes through explicit `try*` action methods.
- **Deterministic Parsing**: Parse `Unique` placeholders and text deterministically with character-by-character scanning (e.g. `TranslationExtensions.parsePairs`).
- **Feature Gating**: Gate Civ IV mechanics behind `ModOptions` uniques/flags and `ModConstants` rather than hardcoding ruleset assumptions.
- **Offline & Asset-Only Modding**: Keep `PlatformSpecific.supportsOnlineMultiplayer` as `false` and preserve `ModCompatibility.isAssetOnlyMod` restrictions.
