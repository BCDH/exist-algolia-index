# Operations

## Indexing Status

The plugin writes deployment-readable indexing status to `algolia-index/status.json` under eXist's configured data directory. The status records are keyed by Algolia index and collection path where a collection is known.

Status states:

- `current`: the latest tracked operation for that index or collection completed successfully
- `degraded`: Algolia rejected or failed a terminal operation such as a batch write, document delete, collection delete, or index drop
- `stale_local_store`: the plugin could not derive collection-delete object IDs from the local Algolia store, usually because the collection was removed before a successful backfill created local state

Investigate failed states in the eXist logs before accepting an installation. A successful operation alone does not establish that the remote index contains every expected record.

## Live vs local-store sync

The plugin's incremental reindex path computes diffs from the local store under `algolia-index/indexes/`. That means a normal `xmldb:reindex(...)` is not a guaranteed recovery path once the local store and live Algolia have drifted apart.

The failure mode this now guards against is simple:

- the local store still contains the full object set for a collection tree
- live Algolia has silently lost some of those objects
- a normal reindex trusts the local snapshot, emits only small diffs, and leaves the live loss in place

Compare the exact sets of record IDs and collection paths before making repairs. If a healthy snapshot and the live index disagree, replay the snapshot. If the snapshot itself is suspect, preserve it for diagnosis before rebuilding. See the [Raskovnik commands](raskovnik/operator-runbook.md#diagnosing-drift) for verification, replay and exceptional reconciliation.

## Backups

Back up the entire `algolia-index/` directory alongside eXist data, including `indexes/`, `requests/`, `document-jobs/`, status and any quarantine evidence. Verify that your backup includes these files separately from XML collections.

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

Trace logging can expose indexed content. Restrict log access and disable tracing after diagnosis.
