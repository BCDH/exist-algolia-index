# AGENTS.md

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
sbt test
sbt assembly
git diff --check
./scripts/test-indexing-status-verifier.sh
```

Useful script syntax checks:

```sh
bash -n scripts/exist-common.sh scripts/exist-local.sh scripts/exist-stage.sh scripts/exist-stage-remote.sh
```

## CI Expectations

GitHub Actions workflow: `.github/workflows/ci.yml`.

CI runs on:

- `ubuntu-latest`, `macos-latest`, `windows-latest`
- Java `17` and `21`

Each matrix job runs:

```sh
sbt --batch -v -Dfile.encoding=UTF-8 assembly
sbt --batch test
```

For release work, local `sbt test` and `sbt assembly` are necessary but not a substitute for CI. After pushing release-prep changes or release commits, check the GitHub Actions result:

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

At the start of Raskovnik work, check the latest [workspace maintenance queue](https://github.com/ttasovac/dotfiles/issues?q=is%3Aissue+%22Raskovnik+workspace+maintenance%22) alongside the Git review. Surface urgent findings and anything that affects the current task. If the evidence is missing, stale, or inaccessible, say so. Routine unrelated work can continue.

Before publishing or promoting an affected component, verify fresh evidence for the exact artifact and target environment. Record the observed version, advisory or support status, applicability, compatible fix or mitigation, and owner. Include inherited findings. Do not publish or promote with missing required evidence or unresolved applicable high or critical findings without the maintainer's explicit acceptance for the exact candidate and environment. Divergence from a supported release requires a separate compatibility decision. Alerting and update PRs do not authorize a merge, release, upgrade, or deployment.

Continue to apply the [pre-release security gate](#pre-release-security-gate). Check Java, Scala/sbt, the Algolia SDK, and the eXist compatibility pin throughout development. Check the resolved runtime graph and scan the exact assembled JAR in archive-aware mode. Verify the scanner recognized expected bundled components and check against archive inventory when metadata is missing. Test the one-entry update offline with synthetic data or in the previously authorized shared staging workflow, never against local Raskovnik eXist or live Algolia during a security scan.

## Workspace Git review

When working in the `raskovnik-fullstack` workspace, use `dotfiles/code/workspaces/raskovnik-fullstack.code-workspace` as the source of truth for workspace membership. It currently lists `raskovnik-dictionaries`, `raskovnik-backend`, `raskovnik-frontend`, `dotfiles`, `exist-algolia-index`, and `raskovnik-language-registry`.

- At the start of Raskovnik work and when resuming it, run `git status --short --branch`, `git worktree list`, and `git branch --verbose --verbose --no-abbrev` in each workspace repo. Check staged, unstaged, and untracked changes, branch upstreams and ahead/behind counts, and status in relevant linked worktrees. Read the target repo’s `AGENTS.md` before editing. Treat existing worktrees and changes as user-owned.
- Fetch the appropriate remotes in repos relevant to the task before drawing conclusions about what needs to be pulled, pushed, or integrated. Compare with the intended base and upstream, which may be different branches. If a fetch is unavailable, state that the comparison uses cached refs. A branch without an upstream can still have a published counterpart.
- Before implementing a fix, opening a branch, or assembling a release, review relevant local and remote topic and release branches, linked worktrees, and open PRs where applicable. Use `git merge-base --is-ancestor` for ancestry and `git log --left-right --cherry-mark --oneline <target>...<topic>` for equivalent patches with different commit IDs. Check the actual diff when the history is unclear.
- Surface pending work early. Name the repo, source and target branches, relevant commits, and recommended action. Suggest a focused commit for ready local edits, a push for reviewed local-only commits, or a fast-forward pull for a clean behind-only branch. Recommend integrating relevant topic work by fast-forward when ancestry and local policy allow. For divergence, explain what each side contains and propose the repo’s approved integration method. Check whether a push triggers CI or deployment. Follow the repo’s own branch policy and existing user authorization for Git operations.
- Before releasing and at handoff, recheck affected repos and dependencies. Verify which commits the tag or artifact contains and whether the intended refs are present remotely. Report which relevant work is committed, pushed, or integrated, and what is still pending.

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

Do not proceed with release tags, release commits, or GitHub Release publication until:

- `git diff --check` passes.
- `sbt test` passes.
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

## Release Procedure

There are no repo-local `prepare-release.sh` or `prepare-next-snapshot.sh` scripts. The maintained release flow for this repo is manual Git tagging plus a GitHub Release with the assembly jar asset.

Do not use `sbt release`, `sbt publishSigned`, or Maven repository publishing unless the maintainer explicitly asks for that workflow. The build is intentionally configured for assembly-jar distribution through GitHub Releases, not Maven repository publication.

Version source:

```text
version.sbt
```

Example format:

```scala
ThisBuild / version := "1.1.3-SNAPSHOT"
```

Release bump policy:

- Use patch-version snapshots after a patch release: for a `1.1.3` release, prepare `1.1.4-SNAPSHOT` afterward.

### Pre-Release Checklist

1. Run the workspace Git review, identify the expected changes and dependency versions, and begin the pre-release security review. Present recommendations and resolve blockers before performing release actions or installing the candidate in shared staging.

2. Confirm `version.sbt` is still on the snapshot for the release candidate, for example `1.1.3-SNAPSHOT`.

3. Run local verification:

   ```sh
   git diff --check
   bash -n scripts/exist-common.sh scripts/exist-local.sh scripts/exist-stage.sh scripts/exist-stage-remote.sh
   ./scripts/test-indexing-status-verifier.sh
   sbt test
   sbt assembly
   ```

4. Run staging validation when the release affects runtime behavior:

   ```sh
   ./scripts/exist-stage.sh run
   ```

   If the assembly was already built and only helper scripts changed:

   ```sh
   ./scripts/exist-stage.sh run --skip-build
   ```

5. Confirm staging reindex/status outcome:
   - Smoke record reaches Algolia.
   - Smoke index is deleted afterward.
   - Target reindex completes.
   - Final status verification says `OK`.
   - No `degraded` or `stale_local_store` record remains in `status.json`.

6. If using Raskovnik backend verification as an additional deployment check, run it from the sibling backend repo:

   ```sh
   cd ../../ttasovac/raskovnik-backend
   ./scripts/exist-remote.sh verify-state --env staging
   ```

   A failure caused by dirty backend dictionary resource hashes is a backend content-state mismatch, not automatically an Algolia plugin failure. Read the XML output before drawing conclusions.

### Commit Before Release

After fixes and validation pass, commit the plugin repo changes before preparing the release version. Keep the commit focused and do not include unrelated sibling-repo changes.

```sh
git status --short
git add <intended files>
git commit -m "Prepare Algolia index release"
```

Use a more specific commit message when appropriate. If the user asked to commit, do it; otherwise confirm before creating release commits/tags.

### Manual Release Flow

1. Change `version.sbt` from `X.Y.Z-SNAPSHOT` to `X.Y.Z`.

2. Run:

   ```sh
   git diff --check
   bash -n scripts/exist-common.sh scripts/exist-local.sh scripts/exist-stage.sh scripts/exist-stage-remote.sh
   ./scripts/test-indexing-status-verifier.sh
   sbt test
   sbt assembly
   ```

3. Commit and tag the release version:

   ```sh
   git add version.sbt
   git commit -m "Release X.Y.Z"
   git tag -a "vX.Y.Z" -m "Release X.Y.Z"
   ```

4. Push the release commit and tag deliberately:

   ```sh
   git push origin master --follow-tags
   ```

   If the branch is not `master`, replace `master` with the current release branch. Do not create the GitHub Release until the `vX.Y.Z` tag exists on `origin`.

5. Confirm the exact assembly passes the pre-release security gate, rescanning if it was rebuilt after tagging. Create the GitHub Release and upload `target/scala-2.13/exist-algolia-index-assembly-X.Y.Z.jar` as the release asset.

6. Change `version.sbt` to the next snapshot, for example `X.Y.(Z+1)-SNAPSHOT`, and build it if requested.

7. Commit the next snapshot:

   ```sh
   git add version.sbt
   git commit -m "Prepare next snapshot"
   ```

### Post-Release Checks

After release/tag/GitHub Release publication:

```sh
git status --short --branch
git tag --points-at HEAD
```

Confirm whether `HEAD` is the release commit or the next-snapshot commit. In the manual flow above, the tag points to the release commit. After the next-snapshot commit, `HEAD` should no longer be the tagged commit.

Build the next snapshot once if requested:

```sh
sbt assembly
```

### GitHub Release Publication

The public GitHub Releases page is the distribution surface for this project. Existing releases at `https://github.com/BCDH/exist-algolia-index/releases` have:

- Tag/name format: `vX.Y.Z`
- Uploaded asset: `exist-algolia-index-assembly-X.Y.Z.jar`
- Human-written release notes

Before creating the GitHub Release, make sure the release tag exists locally and remotely, and make sure the non-snapshot assembly jar exists:

```sh
git tag --list "vX.Y.Z"
git ls-remote --tags origin "vX.Y.Z"
test -f target/scala-2.13/exist-algolia-index-assembly-X.Y.Z.jar
```

Prepare release notes in a temporary file. The notes should be concise and operator-facing. Recent release styles:

- `v1.1.2`: short title plus bullet list of operational changes.
- `v1.1.1`: generated full changelog only.
- `v1.1.0`: fuller notes with Highlights, Notable changes, Upgrade notes, and Asset.

For a normal release with explicit notes:

```sh
cat >/tmp/exist-algolia-index-release-X.Y.Z.md <<'EOF'
Release vX.Y.Z

- Summarize the main runtime changes.
- Summarize operator/deploy impact.
- Mention required reindex or status checks if relevant.
EOF

gh release create "vX.Y.Z" \
  "target/scala-2.13/exist-algolia-index-assembly-X.Y.Z.jar" \
  --repo BCDH/exist-algolia-index \
  --title "vX.Y.Z" \
  --notes-file /tmp/exist-algolia-index-release-X.Y.Z.md
```

If the release should be marked as latest, either let GitHub infer it or pass `--latest` when using a `gh` version that supports it. Do not mark a prerelease/snapshot as latest.

Verify the created release:

```sh
gh release view "vX.Y.Z" \
  --repo BCDH/exist-algolia-index \
  --json tagName,name,isLatest,url,assets
```

Confirm the asset list includes exactly the intended release jar:

```text
exist-algolia-index-assembly-X.Y.Z.jar
```

If a release was created with the wrong notes or missing asset, prefer `gh release edit` or `gh release upload` for small corrections. Delete and recreate a release only when the maintainer explicitly approves it.

Do not hotpatch production with staging variables. Production hotpatching goes through `scripts/exist-production-hotpatch.sh` with `EXIST_PRODUCTION_*` variables, and the durable fix is to bake the released plugin into the production image.

## Guarded Raskovnik production handoff

The [guarded production procedure](../../ttasovac/raskovnik-frontend/docs/existdb-server-runbook.md#guarded-production-updates) owns live plugin and image changes on production. Use the exact accepted image or guarded production maintenance flow. Do not run the legacy hotpatch or indexing mutators against live production. Staging mutations must also stop while staging is pinned. Read-only Algolia comparisons remain available.
