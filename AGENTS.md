# Dengjen Werger

Commitment and peer-review layer in front of translation platforms (first target: Kurmanji strings for NVDA on Crowdin). Java 25, Spring Boot 4, Gradle. Read `ARCHITECTURE.adoc` for the current design and `docs/superpowers/specs/2026-09-11-dengjen-werger-design.md` for the reasoning behind it.

## Commands

| Task | Command |
|---|---|
| Run | `./gradlew bootRun` |
| Unit tests, 80% JaCoCo gate, Spotless check | `./gradlew check` |
| Page script tests (Node) | `node --test "src/test/js/*.test.mjs"` |
| Fix formatting | `./gradlew spotlessApply` |
| Integration tests (disposable Compose Postgres) | `./gradlew integrationTest` |
| E2E tests (live Crowdin, manual only) | `./gradlew e2e` |

Run a single test with `./gradlew test --tests 'werger.service.CommitmentEvaluatorTest'`. Run `spotlessApply` before committing; CI fails on formatting.

## Layout

Ports and adapters under `src/main/java/werger/`:

- `domain/`: records, enums, sealed types. Pure data, no I/O.
- `ports/`: interfaces the domain depends on (`TranslationSource`, `Result`, `SourceError`).
- `adapters/`: `crowdin`, `googletranslate`, `db`. Implement ports.
- `service/`: pure logic and orchestration.
- `http/`: thin controllers.

`domain` never imports `adapters` or `http`. Only `http` and Spring configuration know a concrete adapter. Nothing enforces this mechanically, so keep to it by hand.

## Code conventions

- Prefer immutable records and sealed interfaces. Prefer `switch` over `instanceof`.
- Return expected failures as `Result<E, T>` with a sealed error type. Throw only for programmer errors.
- Use `Optional` rather than `null`.
- Compiler runs `-Xlint:all -Werror`, so a warning fails the build.
- Comments explain a constraint the code cannot show, never restate the code.
- Database access uses JDBC on HikariCP against Supavisor's transaction pooler. Keep `prepareThreshold=0` in the JDBC URL; named server-side prepared statements break under transaction pooling.
- Dependency locking is on (`gradle.lockfile`). Regenerate lockfiles with Gradle; never edit them by hand.

## Invariants to protect

- No submission reaches a synced or upstream-pushed state without a completed, valid review.
- A user never reviews their own submission.
- Work-item leasing, the review transition and the points ledger are race-prone. Changes there need a test that exercises the race, not only the happy path.

## Testing

Three tiers, each in its own source set (`src/test`, `src/it`, `src/e2e`); `.github/CONTRIBUTING.adoc` has the full table.

- Unit tests stub outbound HTTP with `MockRestServiceServer` and never touch real infrastructure.
- Integration and e2e tests that need credentials call `assumeTrue(...)` inside the test method so they skip cleanly. Read env vars in the test body, never in a `static` initializer.
- Add or update tests with every behavior change.

## Git and PRs

- Branch from `main`. One concern per PR; keep mechanical cleanup apart from behavior changes.
- Commits and PR titles follow Conventional Commits, as the history shows: `feat: ...`, `fix: ...`, `chore(deps): ...`. Squash-merge uses the PR title. End the title with the issue id (`(#12)`) or `NO_ISSUE`.
- Name branches `<type>/<issue>_<snake_case_description>` (`<issue>` is the bare number, e.g. `149`), or `<type>/NO_ISSUE_<snake_case_description>` when no issue exists.
- Keep pre-existing issues unrelated to the assigned issue out of the change; file an issue for them instead.
- Link the issue the PR completes with a closing keyword (`Closes #12`). Use one keyword per issue.
- CI must be green: tests, Sonar, CodeQL, zizmor. GitHub Actions are pinned by commit SHA with a version comment; keep that when bumping.
- `ROADMAP.adoc` tracks milestone status. Update the row when a task lands.

## Docs

`README.adoc`, `ARCHITECTURE.adoc` and `ROADMAP.adoc` describe the current state and change with the code. Files under `docs/superpowers/specs/` and `docs/superpowers/plans/` are dated records; do not edit them after the fact.

## Org rules
These hold in every ZirekHQ repository. The reasons are in the [decision records](https://github.com/ZirekHQ/.github/blob/main/docs/decisions/README.md); the full list is [`ZirekHQ/.github/AGENTS.md`](https://github.com/ZirekHQ/.github/blob/main/AGENTS.md). If a rule here and a rule above disagree, open an issue in `ZirekHQ/.github` instead of choosing one.
- Nothing derived from eSpeak NG outside espeak-ng-oxide and the current Kurmanji data in eDeng's `edeng-kmr`: no code, data files, rules or recorded output.
- espeak-ng-oxide is a bridge for languages eDeng lacks: only dengjen's `espeak` feature reaches it, App Store builds leave it out, and it retires one language at a time.
- Text-to-phoneme rules, lexicons and normalization belong in eDeng. dengjen picks a language's phonemizer only in `dengjen-phonemizer`.
- eDeng is MPL-2.0 (`edeng-kmr` GPL until the clean pack). App Store builds use only permissive or MPL-2.0 dependencies.
- Every language data file names its real source and licence.
- A language moves to eDeng only with voices trained on its sound set.
- Each feature has one owning repository; check the [ownership table](https://github.com/ZirekHQ/.github/blob/main/docs/architecture.md#who-owns-what) before adding one.
