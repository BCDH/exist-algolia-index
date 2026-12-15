# Mapping XML to Algolia

Start with the [catalog example](../README.md#quick-start). Put one `index` per destination inside `algolia`. The plugin can create a missing index. Use stable IDs to identify the document and each record within it. If you omit `documentId` or `nodeId`, the schema specifies eXist's document or node ID as the fallback.

Algolia writes are sent in batches. The global `batch-size` module attribute defaults to `1000` operations per request. A collection-level `<index>` can override it with `batchSize` if a specific Algolia index needs smaller or larger chunks.

## Field mapping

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
            <index name="my-algolia-index-1" documentId="/path/to/source/@xml:id" visibleBy="/path/to/source" batchSize="1000">
                <rootObject path="/path/to/element" nodeId="@xml:id">
                    <object name="other" path="/further/pathc">
                        <mapping path="/x" type="boolean"/>
                    </object>
                    <attribute name="f1" path="/further/patha"/>
                    <attribute name="f2" path="/further/pathb" type="integer"/>
                </rootObject>
            </index>
        </algolia>
    </index>
</collection>
```

Each `rootObject` selects a record. Its path defaults to the document root. Declare prefixes in `namespaceMappings`. Paths use the plugin's [schema](../src/main/resources/xsd/exist-algolia-index-config.xsd) syntax. They support a limited subset of XPath.

An `object` serializes a subtree as JSON. Use `mapping` for typed values inside it. List objects before attributes. An `attribute` creates a field from XML text or an XML attribute and defaults to a string. Both use `name` for the output field.

### Compact object projections

Use the `etym-languages` projection to compute a compact language field from the current `rootObject`.

```xml
<object name="e" path="." projection="etym-languages"/>
```

It is intended for TEI entry roots. It emits `{"e":{"langs":[...]}}` only when it finds valid etymological language evidence: `lang/@value` or a direct `cit[@type='etymon']/form/@xml:lang` below an `<etym>`. It omits raw XML, etymological prose, and legacy `foreign` or `mentioned` markup. The field is a language-material facet, not a direct-borrowing assertion. Deploy a plugin that supports the projection before deploying a collection configuration that uses it, then reindex through the normal eXist workflow.

## Access control

Without `visibleBy`, the default is public. Map it to the document's visibility metadata and enforce the corresponding restrictions in your search client credentials. Verify the behavior for unauthorized users before indexing private material.

See the [sample XML](../src/test/resources/integration/user-specified-visibleBy/VSK.TEST.xml) and its [collection configuration](../src/test/resources/integration/user-specified-visibleBy/collection.xconf).
