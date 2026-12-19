# Contributing

Start a short-lived topic branch from `dev` and open your pull request against `dev`. Include a test for changed behavior. CI checks the assembly on Linux, macOS and Windows with JDK 17 and 21 and runs the release fixtures.

## Build from source

Use JDK 17 and sbt. The project targets Java 8 bytecode. The build JDK and the JVM used by an eXist installation are separate compatibility decisions.

Use the sbt version pinned in `project/build.properties`. Run `sbt testFull` to execute all tests without reusing cached test results.

During compilation, sbt runs GlassFish XJC on `src/main/resources/xsd/exist-algolia-index-config.xsd` to generate the JAXB configuration classes. Edit the schema and run `sbt compile` to regenerate the sources under `target/`. The compiler runs on a separate classpath and stays out of the assembly.

Run `sbt "Compile / headerCheck; Test / headerCheck"` to check the license references in Java and Scala files. For new project files, use `sbt "Compile / headerCreate; Test / headerCreate"` and review the diff. Preserve existing copyright and license notices. The build checks the original BSD notice in `ExistSpecHelper.scala` separately.

Run `sbt dumpLicenseReport` to generate the dependency license reports in `target/license-reports/`. CI verifies that the CSV includes the Algolia client.

```bash
sbt assembly
```

The assembly is written to:

```bash
target/scala-2.13/exist-algolia-index-assembly-<version>.jar
```

Run `python3 -B scripts/test-release-workflow.py` for the release fixtures. Keep tests isolated from live Algolia and the local development database.

## Branch workflow

If the release branch is still `master`, follow the [coordinated rename](AGENTS.md#rename-the-release-branch-at-the-next-approved-release) before targeting `main` with the next release. Until then, use the instructions on `master` for any urgent hotfix.

- Use `dev` for features, fixes, documentation and dependency updates. Branch from the latest `dev` and target it in the PR.
- For a release, branch `release/X.Y.Z` from the reviewed `dev` commit. Include the stable version and `release-plan.json` in the PR to `main`.
- For an urgent release fix, branch `hotfix/<topic>` from `main` and follow the same release procedure.
- Merge release and hotfix PRs with a merge commit to preserve history. Merging runs CI. Only the [manual release procedure](AGENTS.md#release-procedure) on `main` can publish a JAR.
- After publication, branch from current `dev`, merge `origin/main` into that topic, resolve conflicts and set the next snapshot. Merge its PR into `dev` with a merge commit. Check that `git merge-base --is-ancestor origin/main origin/dev` succeeds after fetching both branches.
