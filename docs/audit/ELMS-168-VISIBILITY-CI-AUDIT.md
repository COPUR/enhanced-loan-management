# ELMS-168 Visibility-Based Free CI Runner Selection Audit & Governance Record

- **Card**: `ELMS-168` (`KaneoTaskId: d0akzji4t3gote4c5r33d58m`)
- **Family**: `LEND`
- **Repository**: `COPUR/enhanced-loan-management`
- **UseCaseId**: `UC-LN-01` | **FeatureSetId**: `LEND-FS-01` | **FeatureId**: `LEND-F08`
- **Gherkin**: `src/test/resources/features/lend/ci_runner_by_repository_visibility.feature`
- **COSMIC / ISO 19761 Functional Size**: `9 CFP` (`FP1=3 CFP`, `FP2=3 CFP`, `FP3=3 CFP`) | **Squad Estimate**: `2 SP`

## Summary of Change

Replaced all 8 hard-coded `runs-on: [self-hosted, linux, copur-free]` declarations across both repository workflows with the free-only, visibility-based GitHub Actions expression:

```yaml
runs-on: ${{ github.event.repository.private && fromJSON('["self-hosted","linux","copur-free"]') || 'ubuntu-latest' }}
```

### Listed Workflows Covered (8 Jobs)
1. `.github/workflows/publication-guardrails.yml` (3 jobs): `local-path-leak-check`, `secret-pattern-scan`, `readme-doc-link-check`
2. `.github/workflows/required-gates.yml` (5 jobs): `build` (`ci/build`), `test` (`ci/test`), `security` (`ci/security`), `regression` (`ci/regression`), `cumulative-regression` (`ci/cumulative-regression`)

## Security & Free-CI Isolation
- When repository visibility is **public** (`github.event.repository.private == false`), all 8 jobs execute on free standard GitHub-hosted `ubuntu-latest` runners, preventing outside/untrusted code from executing on self-hosted runners.
- When repository visibility is **private** (`github.event.repository.private == true`), all 8 jobs automatically restore free `["self-hosted", "linux", "copur-free"]` runners with zero repository variable edits and zero runner re-registrations.
- Zero paid runners, zero spending limit changes, and zero weakened/removed quality gates, coverage thresholds (`>= 85%`), security scans, or required check names.

## Red-First TDD & Locked Test Evidence
- **RED Commit**: `b468fb41d08ebe62be77eaf958b9968f9a777b50`
- **Locked Test**: `scripts/ci/test/ci-runner-visibility.test.mjs` (`chmod 444`, immutable after RED commit)
- **Locked Test SHA-256**: `4fe35d11904f347152073443ac872464843186ff7095f4b07e20f9ea75491f4d`
- **RED Result**: `node --test scripts/ci/test/ci-runner-visibility.test.mjs` failed (`2 pass, 3 fail`, exit code `1`) on `main` head `91ae106fd9d00c1d713b63161a4a3cc72a81331b` due to hard-coded `[self-hosted, linux, copur-free]` entries.
- **GREEN Result**: `node --test scripts/ci/test/workflow-runners.test.mjs scripts/ci/test/ci-runner-visibility.test.mjs` passed (`8/8` tests, `0` failed, `0` skipped).

## Dependency & Feature-Adoption Gate (RULE-GATE-04)
- No application, build, container, or GitHub Action dependency versions were added, upgraded, or downgraded in this change. No new feature adoption action is required.
