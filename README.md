# eXist-db Indexer for Algolia

[![Stable release](https://img.shields.io/github/v/release/BCDH/exist-algolia-index)](https://github.com/BCDH/exist-algolia-index/releases/latest) [![CI](https://github.com/BCDH/exist-algolia-index/actions/workflows/ci.yml/badge.svg)](https://github.com/BCDH/exist-algolia-index/actions/workflows/ci.yml) [![License](https://img.shields.io/badge/license-GPL%203-blue.svg)](LICENSE)

Turn XML documents in [eXist-db](https://github.com/eXist-db/exist) into searchable [Algolia](https://www.algolia.com/) records. Choose which elements become records and which values become searchable fields. The plugin sends changes to Algolia as you edit the XML.

**[Download the stable JAR](https://github.com/BCDH/exist-algolia-index/releases/latest)** · [All releases](https://github.com/BCDH/exist-algolia-index/releases)

The default branch, `dev`, includes unreleased changes. For production, use the documentation at the tag matching your JAR.

![Dictionary autocomplete on Raskovnik](https://i.imgur.com/yqIlRI0.png)

## Quick start

1. [Install the assembly JAR](docs/installation.md) and configure the server with your Algolia credentials.
2. Choose a collection and add the mapping below to its `collection.xconf`. Use a test index and public sample data.
3. Reindex that collection once to upload existing documents. Check the resulting records in Algolia.

For example, consider a catalog with one record per book.

```xml
<catalog id="shelf1">
    <book id="b1"><title>The Odyssey</title></book>
    <book id="b2"><title>The Iliad</title></book>
</catalog>
```

This mapping creates two records in `books`, each with a `title` field. The catalog ID identifies the document and each book ID identifies a record within it.

```xml
<collection xmlns="http://exist-db.org/collection-config/1.0">
    <index>
        <algolia>
            <index name="books" documentId="/catalog/@id">
                <rootObject path="/catalog/book" nodeId="@id">
                    <attribute name="title" path="/title"/>
                </rootObject>
            </index>
        </algolia>
    </index>
</collection>
```

Before uploading restricted data, review [access control](docs/configuration.md#access-control). Back up the entire `algolia-index/` directory with your database. The plugin uses its local snapshot to calculate changes, so an ordinary reindex may leave missing live records unrepaired.

## Documentation

- [Installation](docs/installation.md) covers server configuration and startup.
- [Configuration](docs/configuration.md) covers namespaces, nested objects, typed fields and TEI projections.
- [Indexing](docs/indexing.md) explains initial backfill, transactions and retries.
- [Operations](docs/operations.md) covers status, backups, logging and recovery.
- [Contributing](CONTRIBUTING.md) explains how to build, test and submit changes.
- [Raskovnik operator runbook](docs/raskovnik/operator-runbook.md) covers the dictionary deployment shown above.

## Acknowledgements

Hats off to [Adam Retter](https://github.com/adamretter) for sharing his superb programming skills with us in this project.

This tool was developed in the context of ongoing work at [BCDH](https://www.humanistika.org), including Raskovnik, a Serbian dictionary platform built together with the Institute of Serbian Language.
