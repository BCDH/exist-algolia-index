# Indexing and backfill

Installing or updating the plugin does not by itself upload already-present XML documents to Algolia. After installation, reindex each configured collection in eXist so the configured `rootObject`s are serialized and pushed to Algolia.

Choose the smallest scope that covers the change.

- reindex the full configured collection for a first-time backfill
- reindex a narrower subcollection if your deployment replaced only part of the XML corpus and that subcollection has the relevant Algolia collection config
- avoid reindexing broad parent collections unless they are the intended scope of the Algolia configuration

## Incremental updates

For in-place XML updates, the plugin registers a document trigger and queues a refresh in the edit's transaction. Changes to the same resource in a single transaction share one request, and aborted transactions are not delivered. The plugin does not request a native document reindex, so eXist's native indexes decide how much of the XML tree needs reindexing. No collection configuration change is needed.

After the XML transaction commits, the plugin checks the stored resource and its effective Algolia rules against the last acknowledged snapshot. Identical writes and reindexes reuse that snapshot. A resource with no confirmed fingerprint takes the full extraction path. Changed documents are extracted from committed XML, and failed deliveries retain their pending batches for retry after restart. Deployment verification waits for the collection's queued work before comparing local and live records. `ALGOLIA_DOCUMENT_QUEUE_TIMEOUT_SECONDS` sets the queue wait, which defaults to 1800 seconds.

## Resource types

The following behavior was added after v1.1.10. Check the release notes for your installed version.

The plugin indexes XML resources only. eXist’s stored resource type determines eligibility, regardless of the filename. A collection reindex skips binary files such as `post-install.xq`. When the queue encounters an older request for a binary file, it clears the request without extracting content. If the file replaced indexed XML, the plugin removes the old XML records before acknowledging the request.

See [operations](operations.md) for snapshot backups and recovery. The [Raskovnik rollout plan](raskovnik/vsk-in-place-rollout.md) covers deployment sizing for large documents.
