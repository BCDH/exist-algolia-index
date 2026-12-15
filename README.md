# eXist-db Indexer for Algolia

![Build Status](https://github.com/BCDH/exist-algolia-index/actions/workflows/ci.yml/badge.svg) ![Java 17+](https://img.shields.io/badge/java-17%2B-007396.svg) ![eXist-db 6.4.1](https://img.shields.io/badge/eXist--db-6.4.1-6f42c1.svg) [![License GPL 3](https://img.shields.io/badge/license-GPL%203-blue.svg)](https://www.gnu.org/licenses/gpl-3.0.html)

eXist Indexer for Algolia is a configurable index plug-in for the [eXist-db](https://github.com/eXist-db/exist) native XML database. It uses eXist's own indexing mechanisms to create, upload and incrementally sync local indexes with [Algolia's](http://www.algolia.com) cloud services.

<p align="center">
  <img src="https://i.imgur.com/yqIlRI0.png">
  <span style="color:gray; font-size:0.8rem">Example deployment: autocomplete search on <a href="http://raskovnik.org">http://raskovnik.org</a></span>
</p>

## Installation

This README covers the build, manual installation, and general configuration of the plugin.

### Build

Requirements: Java 17, `sbt`.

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

### Manual install

The plugin JAR must be built and then installed into eXist manually.

1. Build the assembly:

   ```bash
   sbt assembly
   ```

2. Copy the resulting JAR into eXist's plugin/library directory.

3. Add the Algolia module to `conf.xml` inside `indexer/modules`:

   ```xml
   <module id="algolia-index"
       class="org.humanistika.exist.index.algolia.AlgoliaIndex"
       application-id="YOUR-ALGOLIA-APPLICATION-ID"
       admin-api-key="YOUR-ALGOLIA-ADMIN-API-KEY"
       batch-size="1000"/>
   ```

4. Add the dependency entry to `startup.xml`:

   ```xml
   <dependency>
       <groupId>org.humanistika.exist.index.algolia</groupId>
       <artifactId>exist-algolia-index</artifactId>
       <version>VERSION_FROM_VERSION_SBT</version>
       <relativePath>exist-algolia-index-assembly-VERSION_FROM_VERSION_SBT.jar</relativePath>
   </dependency>
   ```

5. Restart eXist.

6. Reindex the configured collections so already-present data is pushed into Algolia.
   The correct reindex target depends on your own collection structure. Reindex the collection or subcollection whose `collection.xconf` contains the Algolia index configuration.

## Configuration

For a single collection in eXist, you can put data into one or more indexes in Algolia, just create an "index" element inside the "algolia" element for each index and give it the name of the Algolia index, if the index doesn't exist in Algolia it will be automatically created for you.

For incremental indexing to work, you need to have two sets of unique ids, one for each document in the collection (documentId) and one for each rootObject (nodeId).

Algolia writes are sent in batches. The global `batch-size` module attribute defaults to `1000` operations per request. A collection-level `<index>` can override it with `batchSize` if a specific Algolia index needs smaller or larger chunks.

```xml
<collection xmlns="http://exist-db.org/collection-config/1.0">
    <index>
        <algolia>
            <namespaceMappings>
                <namespaceMapping>
                    <prefix>xml</prefix>
                    <namespace>http://www.w3.org/XML/1998/namespace</namespace>
                </namespaceMapping>
            </namespaceMappings>
            <index name="my-algolia-index-1" documentId="/path/to/unique-id/@xml:id" visibleBy="/path/to/unique-id" batchSize="1000">
                <rootObject path="/path/to/element" nodeId="@xml:id">
                    <attribute name="f1" path="/further/patha"/>
                    <attribute name="f2" path="/further/pathb" type="integer"/>
                    <object name="other" path="/further/pathc">
                        <map path="/x" type="boolean"/>
                   </object>
                </rootObject>
            </index>
        </algolia>
    </index>
</collection>
```

An optional `visibleBy` attribute can be used to restrict data access when searching the Algolia index.

A `rootObject` is equivalent to an object inside an Algolia Index. We create one "rootObject" either for each document, or document fragment (if you specify a path attribute on the rootObject).

An `attribute` (represents a JSON object attribute, not to be confused with an XML attribute) is a simple key/value pair that is extracted from the XML and placed into the Algolia object ("rootObject" as we call it). All of the text nodes or attribute values indicated by the "path" on the "attribute" element will be serialized to a string (and then converted if you set an explicit "type" attribute).

The path for an "attribute" may point to either an XML element or XML attribute node. Paths must be simple, you can use namespace prefixes in the path, but you must also set the namespaceMappings element in the `collection.xconf`.

The XML Schema file [exist-algolia-index-config.xsd](https://github.com/BCDH/exist-algolia-index/blob/master/src/main/resources/xsd/exist-algolia-index-config.xsd) defines and documents the index configuration.

An `object` represents a JSON object, and this is where things become fun, we basically serialize the XML node pointed to by the "path" attribute on the "object" element to a JSON equivalent. This allows you to create highly complex and structured objects in the Algolia index from your XML.

### Compact object projections

An object with a `projection` is computed from the current `rootObject` rather
than serializing XML. The current projection is `etym-languages`:

```xml
<object name="e" path="." projection="etym-languages"/>
```

It is intended for TEI entry roots. It emits `{"e":{"langs":[...]}}` only
when it finds valid etymological language evidence: `lang/@value` or a direct
`cit[@type='etymon']/form/@xml:lang` below an `<etym>`. It omits raw XML,
etymological prose, and legacy `foreign` or `mentioned` markup. The field is a
language-material facet, not a direct-borrowing assertion. Deploy a plugin that
supports the projection before deploying a collection configuration that uses
it, then reindex through the normal eXist workflow.

The `name` attribute that is available on the "attribute" and "object" elements allows you to set the name of the field in the JSON object of the Algolia index, this means that name names of your data fields can be different in Algolia to eXist if you wish.

### Reindexing Existing Data

The plugin indexes XML resources only. eXist’s stored resource type determines eligibility, regardless of the filename. A collection reindex skips binary files such as `post-install.xq`. When the queue encounters an older request for a binary file, it clears the request without extracting content. If the file replaced indexed XML, the plugin removes the old XML records before acknowledging the request.

Installing or updating the plugin does not by itself upload already-present XML documents to Algolia. After installation, reindex each configured collection in eXist so the configured `rootObject`s are serialized and pushed to Algolia.

For in-place XML updates, the plugin registers a document trigger and queues a refresh in the edit's transaction. Changes to the same resource in a single transaction share one request, and aborted transactions are not delivered. The plugin does not request a native document reindex, so eXist's native indexes decide how much of the XML tree needs reindexing. No collection configuration change is needed.

After the XML transaction commits, the plugin checks the stored resource and its effective Algolia rules against the last acknowledged snapshot. Identical writes and reindexes reuse that snapshot. A resource with no confirmed fingerprint takes the full extraction path. Changed documents are extracted from committed XML, and failed deliveries retain their pending batches for retry after restart. Deployment verification waits for the collection's queued work before comparing local and live records. `ALGOLIA_DOCUMENT_QUEUE_TIMEOUT_SECONDS` sets the queue wait, which defaults to 1800 seconds.

Use `./scripts/exist-stage.sh reindex-collection --force /db/apps/raskovnik-data/data/MBRT.RDG` to re-extract the XML and submit any resulting record changes. If live Algolia has drifted and the local snapshot is healthy, use `replay-collection-live` after read-only diagnosis. Keep the `algolia-index/requests/` and `algolia-index/document-jobs/` directories with the local index store when backing up eXist.

In general:

- reindex the full configured collection for a first-time backfill
- reindex a narrower subcollection if your deployment replaced only part of the XML corpus and that subcollection has the relevant Algolia collection config
- avoid reindexing broad parent collections unless they are the intended scope of the Algolia configuration

Raskovnik's [in-place rollout plan](docs/vsk-in-place-rollout.md) records the VSK.SR crossover, the provisional ceiling, and the offline benchmark to repeat on the replacement server before changing deployment.

### Indexing Status

The plugin writes deployment-readable indexing status to `algolia-index/status.json` under eXist's configured data directory. The status records are keyed by Algolia index and collection path where a collection is known.

Status states:

- `current`: the latest tracked operation for that index or collection completed successfully
- `degraded`: Algolia rejected or failed a terminal operation such as a batch write, document delete, collection delete, or index drop
- `stale_local_store`: the plugin could not derive collection-delete object IDs from the local Algolia store, usually because the collection was removed before a successful backfill created local state

The local and staging helper scripts fail verification when `status.json` contains `degraded` or `stale_local_store` records. Resolve those states before treating a deployment as successful. In practice, check the failure message in `status.json` and the Algolia/eXist logs, then retry the targeted reindex or run a wider backfill if the local store is missing the needed collection state.

### Live vs local-store sync

The plugin's incremental reindex path computes diffs from the local store under `algolia-index/indexes/`. That means a normal `xmldb:reindex(...)` is not a guaranteed recovery path once the local store and live Algolia have drifted apart.

The failure mode this now guards against is simple:

- the local store still contains the full object set for a collection tree
- live Algolia has silently lost some of those objects
- a normal reindex trusts the local snapshot, emits only small diffs, and leaves the live loss in place

Use the explicit verification command to compare exact `objectID` sets for one collection tree:

```sh
./scripts/exist-local.sh verify-collection-sync /db/apps/raskovnik-data/data/MBRT.RDG
./scripts/exist-stage.sh verify-collection-sync /db/apps/raskovnik-data/data/MBRT.RDG
./scripts/exist-production-hotpatch.sh verify-collection-sync /db/apps/raskovnik-data/data/MBRT.RDG
```

The check reads the latest local-store snapshot per document directory, filters by exact collection-tree membership, browses the live Algolia index, and compares exact `objectID` sets. It reports:

- local count
- live count
- missing-in-live count
- unexpected-in-live count
- wrong-path live count
- per-collection live counts
- small sample mismatches
- a sync classification and the blast radius for a safe replay

For deeper read-only diagnosis:

```sh
./scripts/exist-local.sh inspect-collection-sync /db/apps/raskovnik-data/data/MBRT.RDG
./scripts/exist-stage.sh inspect-collection-sync /db/apps/raskovnik-data/data/MBRT.RDG
./scripts/exist-production-hotpatch.sh inspect-collection-sync /db/apps/raskovnik-data/data/MBRT.RDG
```

If the local store is healthy and live Algolia drifted or lost records, prefer the safe replay flow:

```sh
./scripts/exist-local.sh replay-collection-live /db/apps/raskovnik-data/data/MBRT.RDG
./scripts/exist-stage.sh replay-collection-live /db/apps/raskovnik-data/data/MBRT.RDG
./scripts/exist-production-hotpatch.sh replay-collection-live /db/apps/raskovnik-data/data/MBRT.RDG
```

If live/local sync is already clean but `status.json` is stale or incomplete, refresh the status file directly:

```sh
./scripts/exist-local.sh refresh-indexing-status /db/apps/raskovnik-data/data/MBRT.RDG
./scripts/exist-stage.sh refresh-indexing-status /db/apps/raskovnik-data/data/MBRT.RDG
./scripts/exist-production-hotpatch.sh refresh-indexing-status /db/apps/raskovnik-data/data/MBRT.RDG
```

`reconcile-collection` remains available only as an explicit exceptional fallback. It mutates the local store, is disabled by default for production, and should not be the routine next step after divergence.

When intentionally used, reconcile:

- verifies the collection first
- no-ops when already synced unless `--force` is used
- quarantines matching local-store document directories to `algolia-index/quarantine/<index>/<timestamp>__<collection-slug>/`
- runs `xmldb:reindex(<collection-path>)`
- re-verifies until the live/local sets match or the command times out

Those quarantine backups are intentional forensic evidence. Keep them until you have confirmed the recovery and no longer need the old snapshots.

#### Incident note

The motivating example was a staging `GE.RKMD` incident where the local store still represented the full collection tree, live Algolia no longer did, and an ordinary reindex produced only small diffs instead of a full republish. The initiating record loss remains unknown; the new commands close the persistence gap that let that bad state survive verification.

### Limiting Object Access

You can limit data access by setting the `visibleBy` attribute in `collection.xconf` and mapping it to the corresponding path in your XML data, preferably in the document header.

See the test fixture examples:

- XML: [VSK.TEST.xml](https://github.com/BCDH/exist-algolia-index/tree/master/src/test/resources/integration/user-specified-visibleBy/VSK.TEST.xml)
- Configuration: [collection.xconf](https://github.com/BCDH/exist-algolia-index/tree/master/src/test/resources/integration/user-specified-visibleBy/collection.xconf)

## Enable logging in eXist (optional)

You can see what we are sending to Algolia by adding the following to your `$EXIST_HOME/log4j2.xml` file:

Add this as a child of the `<Appenders>` element:

```xml
<RollingRandomAccessFile name="algolia.index"
        filePattern="${logs}/algolia-index.${rollover.file.pattern}.log.gz"
        fileName="${logs}/algolia-index.log">
    <Policies>
        <SizeBasedTriggeringPolicy size="${rollover.max.size}"/>
    </Policies>
    <DefaultRolloverStrategy max="${rollover.max}"/>
    <PatternLayout pattern="${exist.file.pattern}"/>
</RollingRandomAccessFile>
```

And add this as a child of the `<Loggers>` element:

```xml
<Logger name="org.humanistika.exist.index.algolia" additivity="false" level="trace">
    <AppenderRef ref="algolia.index"/>
</Logger>
```

The log output will then appear in eXist's configured log directory, usually `logs/algolia-index.log` under the active eXist home or container layout, the next time eXist is started.

## Current limitations

When you back up eXist, you should also back up the `algolia-index` directory inside eXist's configured data directory, because it holds the local representation of what is stored on the remote Algolia server. That now includes the `algolia-index/quarantine/` subtree used by explicit reconcile runs. Support for integrating that local store into a native backup/restore workflow may be added later.

## Acknowledgements

Hats off to [Adam Retter](https://github.com/adamretter) for sharing his superb programming skills with us in this project.

This tool was developed in the context of ongoing work at [BCDH](http://www.humanistika.org), including Raskovnik, a Serbian dictionary platform built together with the Institute of Serbian Language.
