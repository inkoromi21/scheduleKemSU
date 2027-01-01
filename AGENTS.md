# Kemsu Schedule — Development Rules

## Workflow
- Implement only the explicitly requested task.
- Use existing architecture and previous stage decisions.
- Read only files directly relevant to the task.
- Avoid repeatedly reading unchanged files.
- Prefer small, precise edits over full-file rewrites.
- Resolve root causes rather than cascading symptoms.
- Do not invent APIs, imports or component signatures.
- Consult documentation only when necessary.

## Approved I.3a architecture
- Follow `docs/Kemsu_Schedule_Master_Roadmap.md` and the accepted extension `docs/stage-I/I.3a-decomposition/I.3a.1a-secondary-decomposition-extension.md`. Keep I.3a.2–I.3a.26 as approved. The Roadmap adds I.3a.27 before I.3a.final to check architecture in qualityCheck. The sequence supersedes the proposal in I.3a.1. Work only on the accepted current scope.
- Target eight ViewModels (AppSession, Auth, OwnSchedule, ExternalSchedule, Profile, Subgroup, Search, Settings) and eight repositories (Auth, OwnSchedule, ExternalSchedule, AcademicCalendar, Study, Profile, Directory, Settings). Introduce each component at its assigned step. ExternalScheduleViewModel belongs to its navigation entry. Keep the others Activity-scoped. No direct ViewModel-to-ViewModel dependencies.
- Architectural control serves correctness, maintainability, readability, separation of responsibilities, and extensibility. Line count is strictly an auxiliary metric: never enforce maximum file sizes, mandatory total LOC reduction, artificial limits on class/function counts, splitting components purely by size, or a permanent ban on adding new ViewModels or repositories. The current eight ViewModels and eight repositories reflect the approved composition of existing functionality, not a universal quota for future features.
- Keep a single owner for each cache, session, lock, account generation and request deduplication mechanism. Preserve UDF, Navigation Compose, Room v8, UI-04, offline data, account isolation and network policy.
- Maintain the existing shared test factory entry until I.3a.15. Migrate tests to the final owners with a scenario map and preserve their assertions and specialized fixture behavior.
- Clean up obsolete code, duplicated state, wrappers and dependencies in the component being moved as part of the same step. Leave unrelated project-wide cleanup and historical formatting to I.6. Preserve historical reports.

## Scope and evidence
- Use the Roadmap for scope and progress. Count only accepted, numbered mandatory steps. Record evidence, relevant artifacts, remaining work and limitations in the substage report. Do not start a parallel progress tracker.
- Apply `docs/CONCURRENCY.md` and the semantic rules in `CODE_STYLE.md` to the component being changed. Describe nontrivial effects and ownership in short KDoc. Compare size, functions, dependencies, complexity and baseline at the designated checkpoints using existing reports.
- Keep MVVM, manual DI and Ktor. Do not introduce Hilt, Dagger, Koin, a global event bus, Redux store, mandatory MVI or state machine frameworks, blanket base classes, per-class interfaces, mandatory UseCases or complex DSLs without a concrete need and owner approval. Do not add initiatives to the mandatory plan without approval.
- Prioritize supported EIOS access in I.4 after I.3a. Offline fixtures do not prove server compatibility. Keep CI and Demo independent of live EIOS and exclude test data and authentication substitutes from Release. Unconfirmed access, SEC-01 and unresolved high user-security risks block public release.
- Defer module migration and cross-platform work to stage II and teacher features to stage III. Conditional tools require evidence. Optional backlog items are not Android acceptance criteria.

## Restrictions
- Do not run full regression, unrequested builds, or heavy checks outside the Resource-Saving Verification Policy below.
- Do not execute state-modifying Git commands (`git add`, `git commit`, `git push`, etc.).
- Do not launch subagents.
- Do not update dependencies unless explicitly requested.
- Do not perform unrelated refactoring.
- Do not modify EIOS integration before stage 6.5 / `I.4`.
- Preserve existing UI and user-facing behavior.
- Do not create extensive reports unless requested.

## Completion
- The user performs Git operations and final acceptance.
- Report changed files, implemented behavior, executed checks, checks deferred to section regression, and limitations.
- Never claim unexecuted tests passed.
- Keep the final response concise.
- Stop once the requested task is implemented.

## Code Style
- Follow the project standard in `CODE_STYLE.md`.
- All new code changes must comply with `CODE_STYLE.md`.
- Existing style violations are fixed only in dedicated Roadmap substages (such as `I.6.6` and `I.6.8`), not opportunistically during unrelated tasks.
- Do not unilaterally change agreed Code Style rules without owner approval.
- Do not perform mass reformatting of existing source files unless explicitly assigned.
- Keep architectural/functional changes separate from mass formatting changes.
- All historical documentation preservation rules in `Documentation & Reporting` continue to apply.

## ktlint Baseline Maintenance
Use `tools/ktlint_baseline.py` (Python 3 stdlib, no extra dependencies) whenever a substage modifies legacy Kotlin files covered by `config/ktlint/baseline.xml` or adds new Kotlin files. Never apply this workflow to `config/detekt/baseline.xml` (detekt uses signature-based matching and is verified separately). Skip this workflow entirely when no Kotlin files are changed.

Sequence when legacy Kotlin files are modified:
1. Before editing legacy Kotlin files, save a working-copy snapshot (captures current files, baseline entries, SHA-256 checksums, and `.editorconfig`):
   `python3 tools/ktlint_baseline.py snapshot --snapshot build/ktlint-baseline-snapshots/<substage> --files <relpath1> [<relpath2> ...]`
2. Perform the requested refactoring and keep all new/modified code compliant with `CODE_STYLE.md`.
3. Generate the full diagnostic ktlint XML report (a non-zero exit code is expected while historical violations exist):
   `./gradlew ktlintCheckFull --offline`
4. Analyze and classify findings without modifying `config/ktlint/baseline.xml` (add `--new-files ...` for newly created files and explicit `--move OLD=NEW` only when moving proven historical blocks):
   `python3 tools/ktlint_baseline.py analyze --snapshot build/ktlint-baseline-snapshots/<substage> [--new-files <new1> ...] [--move OLD=NEW]`
5. Fix all `NEW` and `AMBIGUOUS` violations directly in Kotlin source code; never hide them in baseline.
6. Re-run `./gradlew ktlintCheckFull --offline` and `tools/ktlint_baseline.py analyze ...` until `new=0`, `ambiguous=0`, and `apply_allowed: YES`.
7. Apply only proven historical coordinate updates and confirmed removals (creates a local backup and writes atomically):
   `python3 tools/ktlint_baseline.py apply --snapshot build/ktlint-baseline-snapshots/<substage> [--new-files <new1> ...] [--move OLD=NEW]`
8. Verify `:ktlintCheck --offline` passes with exit code `0`. Run `:detektCheck --offline` or `:app:lintDebug --offline` only when structurally relevant; defer the full aggregated `./gradlew qualityCheck --offline` to the section's final regression checkpoint unless specifically justified.

## Verification & Resource-Saving Policy
Mandatory for all substages and all agents (enacted by project owner decision). Goal (guideline, not a formal quota): reduce heavy checks by 5–10x and total checks by 3–5x without weakening quality or safety.

### Minimal Sufficient Checks by Change Type
Choose checks strictly by the nature of the change:
- **Audit and documentation:** no Gradle commands.
- **Formatting:** only relevant Code Style checks (`:ktlintCheck`, `tools/ktlint_baseline.py`).
- **Moving or renaming components:** required compilation and checks for affected contracts.
- **Business logic changes:** targeted unit tests.
- **UI changes:** compilation and necessary targeted UI checks.
- **Architectural refactoring:** targeted tests of directly affected components and their interactions.
- **Security, auth, and storage changes:** necessary domain-specific checks proportional to real risks.
- If running tests already compiles the code, do not run compilation separately.
- Do not build or test all build configurations when unrelated to the change.

### Full Regression Policy
- Full Debug and StorageCheck unit-test suites, all control builds, full `connectedStorageCheckAndroidTest`, Release builds, and aggregated `qualityCheck` are executed **only at final checkpoints of major Roadmap sections** (e.g., `I.3.13`, `I.3a.final`, `I.6.11`, `I.8.1`).
- Unplanned extended checks are permitted only with concrete technical justification.
- Never run full regression after every substage.
- **Burden of proof:** the agent must justify adding extra checks, not skipping unnecessary ones.

### Time, Quota & Context Efficiency
- Do not re-run passing checks if related code did not change.
- After fixing an error, re-run only the affected checks.
- After pure formatting fixes with unchanged semantics, do not re-run functional tests.
- Combine compatible Gradle tasks into single invocations.
- Reuse existing XML test reports and logs instead of re-running tasks.
- Use incremental builds and existing Gradle cache; never run `clean` without technical necessity.
- Check `ktlint` only to the necessary extent while preserving `tools/ktlint_baseline.py` guarantees.
- Read only directly relevant sections of documentation and source files; do not repeat completed audits or re-read whole previously studied documents.
- Do not recreate tools that already exist in `tools/` (such as `tools/ktlint_baseline.py`).
- Do not add redundant tests that duplicate existing coverage.
- Do not emit long intermediate logs or repetitive waiting messages.

### Quality Guardrails
- Never weaken tests, security, architectural boundaries, Code Style, or data integrity to save time or tokens.
- Never hide new violations or known defects (such as `RISK-01` and `RISK-06`).
- In substage reports, briefly list both executed checks and checks deferred to the section's final regression checkpoint.

## Documentation & Reporting
- Before starting each substage, read the relevant previous reports (`docs/INDEX.md`, themed section directories under `docs/stage-I/`, e.g. `docs/stage-I/I.4-eios/`) and the current issue registry (`docs/KNOWN_ISSUES.md`).
- **Directory organization rules (permanent):**
  1. Each substage report is stored in the themed directory of its Roadmap section (e.g. `docs/stage-I/I.1-baseline/`, `docs/stage-I/I.2-stabilization/`, `docs/stage-I/I.3-architecture/`, `docs/stage-I/I.3a-decomposition/`, `docs/stage-I/I.4-eios/`).
  2. Do not place substage reports directly in `docs/` or directly in `docs/stage-I/` when a themed section directory exists for them.
  3. Project-wide documents remain in common directories (`AGENTS.md` and `CODE_STYLE.md` in repo root; `INDEX.md`, `KNOWN_ISSUES.md`, `Kemsu_Schedule_Master_Roadmap.md`, `CONCURRENCY.md` in `docs/`).
  4. Preliminary audits, final reports, and diagnostic materials are placed inside their respective section directories (e.g. `docs/stage-I/I.4-eios/preaudit/`).
  5. When starting a new Roadmap section, creating its themed directory is allowed; do not pre-create empty folders for future sections without files.
  6. Keep `docs/INDEX.md` up to date on every change.
  7. Keep internal documentation links working (prefer portable relative links).
  8. Never delete historical documentation.
  9. Agents must never commit documentation or code (`git add`, `git commit`, `git push`, `git mv` are forbidden).
  10. Whenever moving documents (using ordinary filesystem operations), verify all internal links and content integrity.
  11. Keep pre-Roadmap reports under `docs/archive/<original-stage>/` and link them in `docs/archive/INDEX.md`. Preserve original numbering separately from the active Roadmap.
- Every completed substage must have a permanent Markdown report stored in the repository (this applies to analytical tasks, audits, research, code changes, testing, and acceptance).
- Each report must include: substage number, goal, baseline Git commit, performed actions, factual results, changed files, executed verification results, checks deferred to the section's final regression checkpoint, discovered issues, limitations, and conclusion.
- Analytical tasks do not allow modifying production or test code, but permit creating the required technical report and updating the relevant documentation registries (`docs/INDEX.md`, `docs/KNOWN_ISSUES.md`).
- Historical reports must be preserved after substages complete and after the issues described in them are resolved.
- Never delete historical reports during project cleanup, directory reorganization, stage completion, or Kotlin Multiplatform migration.
- If a document becomes outdated, mark it as historical or superseded by a newer document while preserving its original content.
- Clearly mark additions and corrections to historical reports; never rewrite development history retroactively.
- Never include passwords, tokens, cookies, signing keys, unredacted EIOS responses, or personal data in documentation.
- Keep documentation suitable for Git storage and context handoff between different AI agents.
- Project documentation is stored locally and is not committed by the agent; Git commits are created exclusively by the project owner.
- Antigravity, Codex, and OpenCode must never run `git add`, `git commit`, or `git push` autonomously; other state-modifying Git operations require explicit owner permission.
- Preserve existing user staged changes and untracked files; never clear the working copy or rewrite Git history.
- In the final response, list the paths of all created or updated documentation files.
- Do not proceed to the next substage without acceptance of the current substage.
- Unauthorized deletion of documentation or previous research artifacts is forbidden.
