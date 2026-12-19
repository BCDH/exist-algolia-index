# AGENTS.md

For Raskovnik, start with [Workspace Git review](#workspace-git-review) and report pending work.

For routine work on this exact origin, follow the Raskovnik dev integration policy in the personal Codex instructions. Use git and gh directly. Promotion, publication and deployment require separate authorization.

Guidance for future Codex work in this repository.

## Repository

This repo builds the eXist-db Algolia index plugin:

- Main package: `org.humanistika.exist.index.algolia`
- Version source: `version.sbt`
- Assembly artifact: `target/scala-2.13/exist-algolia-index-assembly-<version>.jar`
- Important runtime state: `algolia-index/` under the eXist data directory
- Deployment status file: `algolia-index/status.json`

Do not print secrets from `.env`, eXist `conf.xml`, SSH commands, Docker env, or Algolia API headers in final answers. If command output includes secrets, summarize without repeating them.

## Local development eXist-db policy

Local development eXist-db installations must not install or enable this plugin. Before local Raskovnik installation or reindexing, confirm that legacy Algolia module declarations, startup dependencies, and runtime plugin JARs have been removed. Do not invoke Algolia synchronization, replay, reconciliation, or plugin smoke tests against the local development database, and do not require local plugin status checks. `scripts/exist-local.sh` is legacy plugin installation/test tooling, not routine development setup.

After confirming plugin absence, use `RASKOVNIK_SKIP_ALGOLIA_VERIFICATION=1` for local backend install and verification commands. Ordinary plugin unit tests and assembly builds do not authorize installing the resulting JAR into local eXist. Staging and production retain their plugin installation, indexing, and verification requirements.

## Core Commands

Run these from this repo unless noted.

```sh
sbt testFull
sbt assembly
git diff --check
./scripts/test-indexing-status-verifier.sh
```

Useful script syntax checks:

```sh
bash -n scripts/exist-common.sh scripts/exist-local.sh scripts/exist-stage.sh scripts/exist-stage-remote.sh
```

## CI Expectations

GitHub Actions workflow: `.github/workflows/ci.yml`. CI runs on PRs, pushes to `dev` and the release branch (`master` during transition, then `main`), and manual dispatches. Topic-branch pushes do not duplicate PR checks.

On ordinary pushes and PRs to `dev`, [the CI classifier](scripts/ci_scope.py) selects lightweight validation only for regular Markdown files in its root guide list or under `docs/`. Mixed changes, uncertain comparisons and release or hotfix PRs run full validation. The six assembly checks keep their names and record the documentation decision on Linux without building. The release fixtures still run. Check the job summary before treating a result as platform coverage. All pushes and PRs to either release branch name use the full matrix. Use manual dispatch with the Apple Silicon option off to request full validation.

Full CI runs on:

- `ubuntu-latest`, `macos-26-intel`, `windows-latest`
- Java `17` and `21`

For optional Apple Silicon compatibility checks, select **Actions → CI → Run workflow** and enable **Run only the two Apple Silicon compatibility jobs**. This runs Java 17 and 21 on `macos-26`. The protected branch and release script require both Intel jobs in the regular matrix.

Each full matrix job runs the following commands.

```sh
sbt --batch "Compile / headerCheck; Test / headerCheck"
sbt --batch -v -Dfile.encoding=UTF-8 assembly
sbt --batch testFull
sbt --batch dumpLicenseReport
```

For release work, local `sbt testFull` and `sbt assembly` are necessary but not a substitute for CI. After pushing release-prep changes or release commits, check the GitHub Actions result:

```sh
gh run list --repo BCDH/exist-algolia-index --limit 5
gh run watch --repo BCDH/exist-algolia-index
```

The build uses `javacOptions ++= Seq("--release", "8")`, while CI validates with modern JDKs. Do not remove Java 8 bytecode compatibility without an explicit compatibility decision.

The main plugin install/test helpers are:

- `scripts/exist-local.sh` is legacy tooling and must not target the local development database.
- `scripts/exist-stage.sh`
- `scripts/exist-stage-remote.sh`
- `scripts/exist-production-hotpatch.sh`

`scripts/exist-stage.sh` is the local SSH wrapper. It uploads the assembly and helper scripts, then runs `exist-stage-remote.sh` on the staging host.

Common staging commands:

```sh
./scripts/exist-stage.sh run
./scripts/exist-stage.sh run --skip-build
./scripts/exist-stage.sh run --skip-reindex
./scripts/exist-stage.sh reindex-collection /db/apps/raskovnik-data/data
./scripts/exist-stage.sh reindex-collection /db/apps/raskovnik-data/data/MBRT.RDG
./scripts/exist-stage.sh verify-collection-sync /db/apps/raskovnik-data/data/MBRT.RDG
./scripts/exist-stage.sh reconcile-collection /db/apps/raskovnik-data/data/MBRT.RDG
```

## Indexing Status

The plugin writes deployment-readable state to:

```text
<exist-data-dir>/algolia-index/status.json
```

States:

- `current`: indexing for that index/collection is healthy.
- `degraded`: Algolia write/delete failed; retry/reindex is needed.
- `stale_local_store`: the plugin could not derive collection-delete object IDs from the local store.

Staging and production verification should fail when `status.json` contains `degraded` or `stale_local_store`. Missing `status.json` is intentionally treated as OK for first installs and older deployments. Local development does not install the plugin or require its status file.

In addition to `status.json`, the helper scripts now expose explicit live-vs-local verification and recovery commands:

- `verify-collection-sync /db/apps/raskovnik-data/data/<DICT_ID>`
- `inspect-collection-sync /db/apps/raskovnik-data/data/<DICT_ID>`
- `replay-collection-live /db/apps/raskovnik-data/data/<DICT_ID>`
- `refresh-indexing-status /db/apps/raskovnik-data/data/<DICT_ID>`
- `reconcile-collection /db/apps/raskovnik-data/data/<DICT_ID>` as an exceptional fallback only

Operator safety contract after the production incident:

- Never mutate stage or production Algolia before read-only diagnosis.
- `verify-collection-sync` and `inspect-collection-sync` come first.
- If live/local sync is clean but `status.json` is stale or incomplete, use `refresh-indexing-status`.
- If live records drifted under the wrong collection path or live records are missing while the local store is healthy, use `replay-collection-live`.
- Do not treat `reconcile-collection` as the routine next step. It mutates the local store and is disabled by default for production.
- Never copy local-store snapshots from macOS or a workstation without stripping `._*`, `.DS_Store`, and similar sidecar files first.

`reconcile-collection` still quarantines matching local-store document directories under `algolia-index/quarantine/<index>/<timestamp>__<collection-slug>/`, reruns `xmldb:reindex(...)`, and re-verifies until sync converges or times out. Those quarantine directories are intentional forensic backups; do not delete them automatically during the command.

## Raskovnik Staging Notes

Staging uses SSH and a Dockerized eXist container. The relevant env vars live in this repo’s `.env`, with names like:

- `EXIST_STAGE_HOST`
- `EXIST_STAGE_SSH_USER`
- `EXIST_STAGE_CONTAINER_NAME`
- `EXIST_STAGE_ADMIN_PASSWORD`
- `EXIST_STAGE_ALGOLIA_APPLICATION_ID`
- `EXIST_STAGE_ALGOLIA_ADMIN_API_KEY`
- `EXIST_STAGE_REINDEX_COLLECTION`

Do not echo these values.

Known staging caveat from the 1.1.3 pre-release test:

- The container runtime `CLASSPATH` pointed at `/exist/lib/exist-algolia-index-assembly-1.1.2.jar`.
- The staging helper copied the new `1.1.3-SNAPSHOT` jar bytes both to the new versioned filename and to the runtime classpath path, then verified byte equality.
- This means the runtime path name may look old while the file contents are the current build.

Do not use directory existence checks that copy large container directories. The staging image is minimal and may not have a shell or standard tools. For file checks, `docker cp container:/path tmpfile` is fine. For known directories such as `/exist/lib` or `/exist/data`, prefer configured/default paths over probing by copying.

Remote Raskovnik eXist containers are minimal and do not provide `sh`, `bash`,
`ls`, or other shell utilities inside the container. For diagnostics, use
host-level `docker logs`, `docker top`, `docker stats`, `docker inspect`,
bind-mounted logs under `/opt/raskovnik-*-exist/logs`, or
`docker exec ... java org.exist.start.Main client ...` for eXist client checks.

Recent successful staging validation for the 1.1.3-SNAPSHOT candidate on 2026-05-03:

- Installed current assembly into `existdb-stage`.
- Restarted staging eXist.
- Smoke reindex wrote local store JSON and reached Algolia.
- Smoke Algolia index was deleted afterward.
- Full reindex of `/db/apps/raskovnik-data/data` completed in about 6 minutes.
- Final status verification passed: `OK (3 record(s) checked)`.
- `ras` index was queryable afterward and reported 84,846 hits.
- The full reindex produced zero new `ras` additions; all real-index batches were `additions=0 updates=0 deletions=0`.

## Dependency and security maintenance

At the start of Raskovnik work, check the latest [workspace maintenance queue](https://github.com/ttasovac/dotfiles/issues?q=is%3Aissue+%22Raskovnik+workspace+maintenance%22) alongside the Git review. Use the authenticated GitHub CLI directly and skip the GitHub connector for this check.

```sh
gh issue list --repo ttasovac/dotfiles --state all --search '"Raskovnik workspace maintenance" in:title sort:updated-desc' --limit 1 --json number,title,updatedAt,state,body,url
```

Surface urgent findings and anything that affects the current task. Report an access problem only if `gh` fails to access the queue. Flag missing or stale evidence, including an empty search result. Routine unrelated work can continue.

Before publishing or promoting an affected component, verify fresh evidence for the exact artifact and target environment. Record the observed version, advisory or support status, applicability, compatible fix or mitigation, and owner. Include inherited findings. Do not publish or promote with missing required evidence or unresolved applicable high or critical findings without the maintainer's explicit acceptance for the exact candidate and environment. Divergence from a supported release requires a separate compatibility decision. Alerting and update PRs do not authorize a merge, release, upgrade, or deployment.

Continue to apply the [pre-release security gate](#pre-release-security-gate). Check Java, Scala/sbt, the Algolia SDK, and the eXist compatibility pin throughout development. Check the resolved runtime graph and scan the exact assembled JAR in archive-aware mode. Verify the scanner recognized expected bundled components and check against archive inventory when metadata is missing. Test the one-entry update offline with synthetic data or in the previously authorized shared staging workflow, never against local Raskovnik eXist or live Algolia during a security scan.

## Integration and CI efficiency

Identify the target, CI triggers, required checks and deployment effects before pushing. Assemble related changes in focused commits locally. Run inexpensive checks first and avoid intermediate pushes that repeat expensive validation. Reuse an existing PR when suitable. Keep unrelated work, urgent fixes and independently deployable changes separate.

Review changes independently. Reuse evidence only within its tested revision, base, environment and scope. Diagnose shared failures once. Use one PR per coherent batch where PRs apply. Run the full applicable suite on the combined candidate and retain required post-merge checks. Confirm the head and target before merging. Verify integration and recheck source tips before closing superseded PRs. Record validation runs, deferrals and what would unblock them. Preserve all authorization, release and deployment gates.

### Routine dependency updates

Start from the current integration branch. Prefer grouped patch and minor updates within each ecosystem. Review direct and transitive lockfile changes, including hidden major upgrades, and confirm actual test coverage. Test updates with their prerequisites in isolation where practical. Compatible updates across ecosystems may share validation after individual review, including separately assessed majors. Keep security fixes distinct from routine updates in tracking and commits. Separate any changes that require independent validation or rollback.

Target `dev`. Dependabot follows the repository default for both ecosystems. Test each update with its prerequisites on a topic branch in the primary checkout. Apply the [worktree exceptions](#branches-first) only when needed. For assembly changes, compare JAR contents and dependency scans against the baseline and run the isolated Java 8 fixture without live Algolia writes. Check provided libraries against eXist. Run the complete OS and JDK matrix and release fixtures on the combined PR. Use stacked PRs only for genuine dependencies that benefit from separate review.

## Branches first

For Raskovnik work, use a topic branch in the primary checkout listed in the workspace. This includes routine development, maintenance, dependency updates and experiments. Preserve unfinished branches and local edits. Never automatically stash, reset or discard work to switch branches.

Use a temporary linked worktree only when a task needs simultaneous checkouts, incompatible build environments or isolation to protect existing changes. Before creating it, announce the reason, branch or detached commit, exact path and expected lifetime. Advance notice is sufficient under this policy. Use `~/Development/ttasovac/.worktrees/<repository>/<task>/`.

At task completion, remove every temporary worktree you created after verifying preservation. Check for active use, locks, Git operations, staged and unstaged changes, untracked files and valuable ignored files. Confirm that all work to keep, including detached commits and any unique commits in the worktree reflog, is preserved on retained branches or in a verified backup.

Run `git worktree remove` without force from the primary checkout. Verify the remaining checkouts with `git worktree list` and confirm that the branches are intact. If work is unfinished or safe removal is blocked, report the path, branch or commit, reason and remaining cleanup at handoff. Flag unexpected or abandoned worktrees during workspace review. Branch deletion requires separate authorization except for routine cleanup explicitly permitted by the global Git branch lifecycle policy. Preserve permanent branches, active worktrees, backups and any unverified work.

## Temporary artifact cleanup

Keep temporary files in a dedicated task subdirectory of the repository’s ignored build directory, such as `.build/<task>/` or `target/<task>/`. Verify that Git ignores the path. If no suitable directory exists, use a dedicated local scratch directory and report its location.

Before closing the task, verify that all work worth keeping is preserved. Remove the temporary files you created for this task, including comparison scripts, intermediate XML, test fixtures, diagnostic logs and superseded reports. Never clear an entire build directory or delete pre-existing or unrelated files. Preserve standard build outputs and caches according to repository conventions.

Keep recovery bundles until the work they protect is safely integrated or explicitly discarded. Keep reports needed for pending decisions until those decisions are resolved. At handoff, list any retained task artifacts, their locations and why they are still needed.

## Workspace Git review

At every Raskovnik start or resume, run `infra local branches:review --json` once for the six checkouts. From any shell use `python3 -B "$HOME/Development/ttasovac/dotfiles/scripts/maintenance/branches.py" review --json`. Read `summary` and use `inventory` for the full branch report. Review the evidence yourself. A complete run covers the mechanical checks below, so avoid repeating them. Read target instructions, inspect pending work and verify ambiguous histories, release roles and required checks separately.

If the command fails, reports gaps or is unavailable, perform the missing checks manually. For GitHub queries explicitly select the repository belonging to each remote. Report cached or unavailable evidence. The report never authorizes cleanup. Recheck affected repositories at handoff and before release.

1. Read target `AGENTS.md` files before editing. Run `git status --short --branch`, `git worktree list` and `git branch --verbose --verbose --no-abbrev` per repo. Inspect staged, unstaged and untracked files in all worktrees. Preserve user work.
2. Fetch all remotes. Match live heads and open PRs to `git for-each-ref refs/heads refs/remotes`. List each local and remote branch by repo, remote, name and SHA, including branches without upstreams, historical and release branches. Separate stale refs, symbolic HEADs and detached worktrees. Disclose cached data and gaps.
3. Check each local branch against its upstream or published counterpart separately from integration. Compare every tip to the workspace integration target, PR bases and its remote’s default branch. The target is origin/dev after each cutover. Verify release → dev ancestry, with release → stage → dev for frontend. Use the actual protected release branch (main, or master pending its coordinated rename).
4. Test `git merge-base --is-ancestor <tip> <target>` both ways. For outstanding work use `git log --left-right --cherry-mark --oneline <target>...<tip>` and inspect diffs, moves and squash merges. Distinguish ancestry, equivalent patches, unique work, deferrals and unknowns.
5. **Track cleanup separately.** Identical SHAs can share analysis. Keep every name. Classify each branch for retention, review or cleanup, including merged branches and duplicates of a remote default. Before recommending removal check default status, protection, PRs, worktrees and deployment roles. Age or ancestry alone never warrants deletion.
6. **Report before editing, branching or releasing and at handoff.** Require exact coverage by branch name. Compare the inventory and report as sets and fill any gaps. Count repos, branch names and distinct tips separately. Report gaps and pending work regardless of scope. Give repo, branch, SHA, target, reason and action. Explain divergence. Group routine PRs. Name every pending cleanup candidate even when unchanged or identical to the integration target. Carry forward prior alerts until verified resolved or explicitly deferred. Highlight new or changed findings.
7. Recheck affected repos and dependencies at handoff and before releases. Verify tag and artifact contents and local and remote containment. Distinguish uncommitted, committed, pushed and integrated work, including branches you created. Flag unfinished integration. Recommend commits, pushes, fast-forward pulls or integration per policy. Check CI and deployment triggers. Review grants no permission to merge, push, delete or deploy.

## Raskovnik Orchestration

Use the following paths for the other workspace repos from this checkout.

- `../../ttasovac/raskovnik-backend` owns eXist-db packages and deployments.
- `../../ttasovac/raskovnik-dictionaries` owns dictionary source and the pcification pipeline.
- `../../ttasovac/raskovnik-frontend` owns the Laravel frontend and admin UI.
- `../../ttasovac/dotfiles` owns the fish infrastructure helpers and VS Code workspace configuration.
- `../raskovnik-language-registry` owns the language registry source and XAR packaging.

Useful operator shortcut:

- The dotfiles repo has a fish function named `infra` at `../../ttasovac/dotfiles/fish/functions/infra.fish`. Check it when looking for local infrastructure shortcuts or host/container command scaffolding around the Raskovnik stack.

### raskovnik-backend

This repo builds and deploys Raskovnik eXist packages and dictionary XML resources.

Important files:

- `.env`: local/staging/production deploy configuration and secrets. Do not print values.
- `scripts/exist-common.sh`: shared deploy helpers, manifest reading, status checks, smoke tests.
- `scripts/exist-local.sh`: local eXist deployment.
- `scripts/exist-remote.sh`: local operator entrypoint for staging/production over SSH.
- `scripts/exist-remote-helper.sh`: server-side helper uploaded and invoked by `exist-remote.sh`.
- `metadata/dictionary-version-manifest.json`: dictionary versions and hashes.
- `metadata/component-version-manifest.json`: app/data-core versions.
- `dictionaries/<DICT>/src/main/xar-resources/<DICT>.pcified.xml`: dictionary XML resources.
- `data-core/src/main/xar-resources/collection.xconf`: collection indexing config.

Common backend commands:

```sh
RASKOVNIK_SKIP_ALGOLIA_VERIFICATION=1 ./scripts/exist-local.sh run
RASKOVNIK_SKIP_ALGOLIA_VERIFICATION=1 ./scripts/exist-local.sh verify-state
RASKOVNIK_SKIP_ALGOLIA_VERIFICATION=1 ./scripts/exist-local.sh --dict MBRT.RDG run
RASKOVNIK_SKIP_ALGOLIA_VERIFICATION=1 ./scripts/exist-local.sh --all-dicts run
./scripts/exist-remote.sh verify-state --env staging
./scripts/exist-remote.sh run --env staging
./scripts/exist-remote.sh --dict MBRT.RDG run --env staging
./scripts/exist-remote.sh --all-dicts run --env staging
./scripts/exist-remote.sh run --env staging --release-set latest
```

Backend behavior:

- Dictionary deploys update XML resources in existing collections under `/db/apps/raskovnik-data/data/<DICT_ID>`.
- This avoids package removal and prevents eXist/Algolia from seeing a collection deletion.
- `data-core` config updates update `collection.xconf` and then reindex `/db/apps/raskovnik-data/data`.
- Full `verify-state` checks app/data-core versions, dictionary package presence, dictionary collections, resource hashes, API user/group, installed manifests, and Algolia indexing status.
- `--dict ... verify-state` checks only selected dictionaries.

Important recent backend helper fixes:

- Remote `verify-state` must not require `jq` or `shasum` on the staging host.
- It should use `python3` for JSON parsing when checking Algolia status.
- The `exist-remote.sh` wrapper must preserve failing remote helper exit codes.
- Dictionary hash grep checks must not span multiple XML lines; each dictionary line must match on its own.

Staging state observed during the 2026-05-03 pre-release test:

- Backend `verify-state` runs on staging after those helper fixes.
- It correctly fails against the current dirty backend working tree because `GE.RKMD` and `VSK.SR` resource hashes differ from staging.
- This mismatch is a backend content-state issue, not an Algolia plugin reindex failure.

### raskovnik-frontend

This is the Laravel frontend/admin app.

Important files and concepts:

- `.env`: frontend runtime config and deployment-status endpoints/tokens. Do not print values.
- `.env.example`: documents deployment-status config keys.
- `php artisan restxq:cache-clear`: clears only the RESTXQ cache for the active Laravel environment.
- `php artisan deployment-status:write-local`: writes local deployment status.
- `php artisan deployment-status:refresh --target=<env>`: refreshes cached deployment-status data.
- Deployment status endpoint: `/internal/deployment-status`.
- Admin dashboard includes deployment status cards.

Relevant frontend implementation areas:

- `app/Console/Commands/WriteLocalDeploymentStatus.php`
- `app/Http/Controllers/DeploymentStatusController.php`
- `app/Services/DeploymentStatus/*`
- `config/deployment-status.php`
- `resources/views/admin/parts/deployment-status-card.blade.php`
- tests named `DeploymentStatus*` and `LocalDeploymentStatusCollectorTest`

Backend scripts call frontend hooks:

- Local backend deploys default to sibling `../raskovnik-frontend`.
- Remote backend deploys use `RASKOVNIK_REMOTE_<ENV>_FRONTEND_DIR`.
- After backend deploy verification, remote hooks run:
  - `php artisan restxq:cache-clear`
  - `php artisan deployment-status:write-local`
  - `php artisan deployment-status:refresh --target=<env>`

Frontend staging deploy is artifact-based; server deploy normally unpacks a release tarball, links shared state, runs Laravel cache/migrate steps, and switches the `current` symlink. Do not assume editing frontend files locally changes staging.

## Working Tree Discipline

The sibling `raskovnik-backend` and `raskovnik-frontend` worktrees are often dirty when we work on multiple strands at the same time. Do not reset or checkout files there unless explicitly asked. If a temporary dictionary edit is needed for an indexing test, copy the exact file bytes to a temp backup first and restore them exactly afterward.

## Release Guardrails

Do not create a release tag or publish a GitHub Release until:

- `git diff --check` passes.
- `sbt testFull` passes.
- `sbt assembly` passes.
- `./scripts/test-indexing-status-verifier.sh` passes.
- Staging smoke install/reindex passes when requested.
- `status.json` verification reports no `degraded` or `stale_local_store` records.
- The pre-release security gate below is complete.

### Pre-Release Security Gate

Apply this gate to every plugin release and to every Raskovnik eXist image release that bundles this plugin, even if the change is a patch bump or a rebuild with unchanged dependencies. Start the review when preparing the release, before tagging, publishing a JAR or image, or deploying the candidate to shared staging or production. Private CI builds and isolated tests can run before the gate is complete.

1. Inventory the actual release components. Review direct, transitive, and bundled dependencies in the plugin assembly, plus build and release tooling. For an image, also inventory the final base OS packages, the Java distribution and patch level, eXist-db and its bundled libraries, and the plugin JAR. Verify that pinned sources, versions, and digests match the artifacts being shipped.
2. Proactively check current upstream advisories, supported versions, and available security updates for those components. Check vendor or distribution security sources even when the version pin, base image tag, or dependency scan is unchanged. Recommend concrete, compatible updates or mitigations, and explain what would require a separate compatibility change.
3. Use a current vulnerability database to scan the resolved dependencies and built assembly JAR. For an image release, scan the exact final image in CI or locally before any registry push. Check the scanner's coverage of OS packages, the Java runtime, and bundled libraries, and supplement gaps with an inventory and advisory review. Record the scanner and database versions, coverage, candidate commit, and artifact checksum or image digest. If inputs or artifact bytes change, rerun the affected checks before publishing.
4. Triage inherited findings as well as newly reported ones. For each blocking finding, report the affected component and version, advisory, severity, applicability evidence, available fixed version, and recommended fix or mitigation. A clean comparison against the previous release, a green functional test, or a current upstream image tag is not security clearance.
5. Hold publication and shared deployment if a required security check is missing, failed, or stale, if a high or critical finding is unresolved, or if a confirmed applicable security fix has not been applied. Do not waive these because the issue is inherited. Present the findings and recommended fixes to the maintainer before proceeding. Complete all required checks. Any exception for a finding that remains after review requires the maintainer's explicit acceptance of the specific risk and exact candidate. A general request to release is not that acceptance. After fixes, rebuild, retest, and rescan before publishing.

## Integration and promotion

Use the [branch workflow](CONTRIBUTING.md#branch-workflow). The protected default branch is `dev`. Keep both branches protected by PRs, conversation resolution, strict status checks, and blocks on deletion and force pushes. Require all six assembly checks and Release workflow fixtures. Restrict the release environment to the single active release branch. Never extend publication permissions to all protected branches.

### Rename the release branch at the next approved release

If `main` is already the protected release branch, continue to [Release Procedure](#release-procedure). Until cutover, `master` and its publisher remain in service. If an urgent fix must ship first, follow the instructions on that branch and preserve the new release gates when merging its history back into `dev`.

1. Prepare the next genuine `release/*` topic from the approved `dev` revision with the stable version and reviewed plan. Obtain authorization for the rename. Finish any in-flight publication first. Pause new dispatches during the switch.
2. Cover `main` with the same branch rules before renaming `master` at its existing SHA. Verify the SHA, effective rules, required checks and `dev` default. Change the protected `release` environment from `master` only to `main` only. Preserve maintainer approval, administrator restrictions and tag protections.
3. Open the release PR against `main` and follow the procedure below. This revision rejects PRs to `master`. The first merge must bring these workflow changes onto `main`. Wait for the full push checks there before preparing a new candidate. Never reuse a `master` run for `main`.

## Release Procedure

The only publication path is the manually dispatched [Publish plugin release workflow](.github/workflows/release.yml) on `main`. Merging any PR runs CI only. Do not tag manually, draft and publish the JAR by hand, or run `sbt release`, `sbt publishSigned`, or Maven publication. This workflow does not build an eXist image, install the plugin, or deploy anything.

### 1. Review the release PR

Prepare a `release/*` branch from current `dev` or a `hotfix/*` branch from current `main`. Target `main` with a merge commit. Compare all changes since the latest published stable tag. Set `version.sbt` to the intended stable version and add or update `release-plan.json` in the same PR. The plan holds `base_tag`, `bump` (`patch`, `minor`, or `major`), `rationale`, operator-facing `notes`, and `staging_required` (boolean). A patch fixes existing behavior, a minor adds backward-compatible functionality or deprecates it, and a major breaks a supported contract. A snapshot number never determines the bump. Substantial internal improvements may justify a minor bump. Changes to plugin runtime source, build settings, or sbt project files require staging validation. A release-only PR records the decision, so ordinary change PRs do not need version labels.

### 2. Prepare and review the exact JAR

Run **Publish plugin release → Run workflow → main → prepare** after the release PR merges and the six build/test jobs and the release workflow fixtures pass on the resulting SHA. The workflow tests, assembles, inventories and scans the release once. It uploads only an encrypted candidate. The run summary records the commit and JAR SHA-256. Download the encrypted candidate and decrypt it with age 1.4 or newer using the dedicated identity kept in Bitwarden. Restore it to a private local file when needed. Treat the archive contents as private until cleared. Missing scanner coverage or stale evidence blocks publication. Review applicable, inherited, and upstream findings under the [pre-release security gate](#pre-release-security-gate), record the exact artifact hash and any explicit exceptions in the private review, and retain its SHA-256 for the publish dispatch.

```sh
age --decrypt --identity /path/to/private/maintainer.age --output candidate.zip candidate.zip.age
unzip -l candidate.zip
```

If staging validation is required and authorized, verify the decrypted JAR hash and place those exact bytes at `target/scala-2.13/exist-algolia-index-assembly-X.Y.Z.jar` in a checkout of the candidate. Run `./scripts/exist-stage.sh run --skip-build` and record the serving JAR hash and result. Do not share a candidate with staging before the security review or while staging is pinned. Confirm the smoke record arrived, the smoke index was removed, the target reindex completed, and no indexing status reports `degraded` or `stale_local_store`. Do not test by installing the plugin in local development eXist.

### 3. Publish deliberately

Run the same workflow on `main` with `publish`, the successful prepare run ID, the approved `jar_sha256`, and a `review` JSON object. Set `security_record_sha256` to the private review file hash and `staging` to `passed` or `not-required`. In `findings`, list every exact `package@version#advisory` key in the candidate's `coverage.high_critical`, with `not-applicable` or explicitly `accepted` as the value. Leave `findings` empty only when the list is empty. Do not put credentials, private applicability reasoning, or host details in workflow inputs. Approve the protected `release` job only after checking the exact JAR and evidence.

A review with successful staging validation and no high or critical findings has this shape:

```json
{"security_record_sha256":"<64 lowercase hexadecimal digits>","staging":"passed","findings":{}}
```

The publisher refuses stale branch or scan evidence and never rebuilds. It creates an annotated `vX.Y.Z` tag, verifies the draft's single `exist-algolia-index-assembly-X.Y.Z.jar` asset, and publishes it. For a transient failure, retry with the exact original prepare run and hash while its evidence is current. Do not move an existing tag or overwrite an asset. A mismatch or expired evidence after partial publication needs separate maintainer review. Verify the release tag, asset digest, and public notes, then merge the released `main` history back into `dev` through a topic PR and set the next snapshot there.

The repository owner configures the `release` environment for `main` only, with maintainer approval and no administrator bypass. Configure `MAINTAINER_AGE_RECIPIENT` and `PUBLISHER_AGE_RECIPIENT` as public repository variables. Store the publisher's private age key and the dedicated, repo-scoped GitHub App key in the environment as `RELEASE_AGE_IDENTITY` and `RELEASE_APP_PRIVATE_KEY`, with `RELEASE_APP_ID` as an environment variable. The App needs only Contents write, and only the App may create official `v*` tags. Block official tag updates and deletions separately. Enable release immutability for future releases. Never store the maintainer's age private key in GitHub or print any private key.

## Guarded Raskovnik production handoff

The [guarded production procedure](../../ttasovac/raskovnik-frontend/docs/existdb-server-runbook.md#guarded-production-updates) owns live plugin and image changes on production. Use the exact accepted image or guarded production maintenance flow. Do not run the legacy hotpatch or indexing mutators against live production. Staging mutations must also stop while staging is pinned. Read-only Algolia comparisons remain available.
