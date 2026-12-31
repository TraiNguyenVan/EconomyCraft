# AGENTS.md

Operational guidance for agents and contributors. The code is authoritative: if a claim here contradicts
the implementation, correct the guidance.

## Project map

- `api/`: public API v1 (`com.reazip.economycraft.api.v1`).
- `common/`: shared logic and Minecraft compatibility source sets.
- `fabric/`, `neoforge/`: loader entrypoints and loader-specific mixins.
- `wiki/`: canonical player, server-owner, and integrator documentation read directly by Docusaurus; see [contributor docs](docs/contributing/documentation.md).
- `.specify/memory/constitution.md`: normative project principles. This file provides operational mechanics.

EconomyCraft is a server-side Architectury mod for Fabric and NeoForge. It must work with an unmodified
vanilla client: no client mod, custom packets, or registered `MenuType`. UI uses vanilla
`AbstractContainerMenu` and `MenuType.GENERIC_9xN`.

## Rules for changes

- **Contributions:** follow the [contribution workflow](docs/contributing/workflow.md) for commit and pull request rules.
- **Versioning (`MAJOR.MINOR.PATCH`):** Bump `PATCH` (third number, e.g. `1.13.1` -> `1.13.2`) for normal mod releases on the same Minecraft version. Bump `MINOR` (second number, e.g. `1.13.x` -> `1.14.0`) only when targeting a new Minecraft minor version (e.g. `26.3` -> `26.4`). Bump `MAJOR` (first number, e.g. `1.x.y` -> `2.0.0`) only when targeting a new Minecraft major version (e.g. `26` -> `27`).

- **API thread safety:** every public `api/v1` path must call `requireServerThread()`. The implementation is
  `common/.../api/v1/EconomyCraftApiBootstrap.java`, not an `EconomyCraftApiImpl`.
- **Balance mutations:** route all player-facing balance changes through the asymmetric
  `EconomyManager.transferMoney(from, to, debitAmount, creditAmount, source, detail)`. Levies are burned;
  never credit a tax sink or split a transfer into separate debit and credit operations.
- **Fiscal sources:** add every new levy or rebate to `EconomyManager.FISCAL_SOURCES` or it will affect
  leaderboard and scoreboard totals incorrectly.
- **Mutation source names:** use lowercase `economycraft:` sources, with ShopGuard integration money as the
  exception (`shopguard:`). `MutationSource` validates the namespace, reason, and single colon.
- **Tuning:** put rates, thresholds, weights, durations and colours in `EconomyConfig`; new numeric keys use
  clamp-and-warn validation. Defaults come from `common/src/main/resources/assets/economycraft/config.json`.
- **Persistence:** one SQLite file (`data/economycraft.db` via `db/EconomyDatabase`) — every legacy
  JSON document lives as a Gson-payload row in `documents`, villager gossip keeps relational tables in the
  same file. Writes are synchronous on the server thread; legacy files import once, then archive. Never use
  NBT for mod state.
- **Compatibility:** vanilla API differences belong in matching compat forks, not version checks in shared
  logic. Source sets include `main`, `modern` and `unobfuscated`.
- **Mixins:** Fabric and NeoForge sets intentionally differ. Fabric has toll pressure plate/base plate/hopper
  mixins; NeoForge has `ProfessionBreakMixin`. Make an explicit loader decision for every new hook.
- **ShopGuard:** claims belong to the external Fabric-only ShopGuard mod. EconomyCraft's reflective,
  optional bridge is in `common/.../integration/`; do not move claim logic into EconomyCraft. The Communism
  `Tài trợ` buff is intentionally unimplemented and read-only.
- **Faction/profession invariants:** a player with neither faction nor profession remains exempt and pays the
  pre-update tax. Lockouts use wall-clock time, faction taxes use online time, and effect cooldowns use
  wall-clock time.
- **Existing data:** load existing balance, stats, auction, order and toll files unchanged. Do not add
  `EconomyPaths.DATA_FILES` or `SETTINGS_FILES` entries without considering `/eco import` behavior.
- **Docs:** document only shipped commands, permissions, config keys and API types. Never state raw test
  counts; coverage varies by target. See [documentation guidance](docs/contributing/documentation.md).

## Build and verification

Minecraft 26.4.1 (Java 25) is the only supported target, for both Fabric and NeoForge. `mcTargets` in
`build.gradle` holds exactly one entry; `-Pminecraft_version=<other>` fails fast rather than compiling
against an unsupported API. Source sets are `main` plus the `modern` and `unobfuscated` compat forks;
`test26_4_1` adds the 26.4.1-only tests.

```sh
./gradlew build                          # common tests + both loaders
./gradlew :common:test                   # common-module tests
./gradlew -Pfilter_platforms=fabric :fabric:build
./gradlew -Pfilter_platforms=neoforge :neoforge:build
```

Common tests live in `common/src/test`; 26.4.1-only tests live in `common/src/test26_4_1`. CI (`.github/workflows/ci.yml`)
is the build authority: deployable jars come from Actions runs (PRs) or GitHub Releases (`v*` tags). Invoke Gradle
locally only for the exceptional rollback case — expired artifact and no release; the commands above describe what
CI runs.

## High-risk checks

- Route every tax calculation through `tax/TaxPolicy` and `TaxScope`, including displayed quotes and charged
  amounts. The invariant is not mechanically enforced; search for inline tax multiplication.
- A failed debit/refund is not always a no-op: the refund can fail with `MAX_BALANCE_EXCEEDED`. Do not update
  levy or rebate bookkeeping as if a failed debit succeeded.
- When checking a vanilla hook, follow the call chain one level deeper and verify the actual signature and
  checks. The 26.4.1 deobfuscated sources may be empty, requiring bytecode inspection.
- Display helpers must not create balances. Never conjure an account from an unverified name.
- The `/ah` buyer pays the tax; there is no seller-side listing fee.

<!-- graphify-rules-start (managed by `graphify init`) -->
## Use Graphify before grep

This repository is indexed by Graphify: a code graph over its call, dependency, and test structure, exposed
through a connected Graphify MCP server. Before reaching for grep or reading files, use the Graphify tools
your MCP client lists (their exact names and descriptions are in the server's tool list) for what the graph
knows and a text search does not:

- find where a symbol, function, or class is defined (instead of grepping for it)
- understand how something works, or where a behavior is handled
- find who calls a function, or what it calls
- see what a change affects (its blast radius) and which tests cover it
- map a file's dependencies and dependents

Fall back to grep or file reads only for what the graph does not model: literal string or comment matches,
non-indexed files, or reading a file you have already located.

Graphify is optional and per-maintainer. It needs both an MCP client configured with the Graphify server and a
signed-in account with access to this repository's workspace; listing or querying the graph without that
authentication returns nothing. If your agent lists no Graphify tools — because the server is not configured or
you are not signed in — ignore this section and work as before. Nothing else in this file depends on it.
<!-- graphify-rules-end -->

For domain-specific verification notes, see [toll contributor guidance](docs/contributing/tolls.md). For
architecture traps and invariants, see [the contributor reference](docs/contributing/architecture.md).
