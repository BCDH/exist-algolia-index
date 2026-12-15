# Installing the plugin

Download the assembly JAR from the [latest stable release](https://github.com/BCDH/exist-algolia-index/releases/latest). Read the documentation at the matching tag. For a development build, follow the [build instructions](../CONTRIBUTING.md).

## Manual installation

These steps apply to an eXist distribution that uses `startup.xml`. For an image that starts from an uber JAR, include the plugin on the startup classpath. Editing `startup.xml` alone will have no effect there.

Keep the admin key on the server. Restrict access to configuration files and never commit credentials. Replace both version placeholders with the downloaded version without its leading `v`.

1. Copy the assembly JAR into eXist's plugin/library directory.

2. Add the Algolia module to `conf.xml` inside `indexer/modules`:

   ```xml
   <module id="algolia-index"
       class="org.humanistika.exist.index.algolia.AlgoliaIndex"
       application-id="YOUR-ALGOLIA-APPLICATION-ID"
       admin-api-key="YOUR-ALGOLIA-ADMIN-API-KEY"
       batch-size="1000"/>
   ```

3. Add the dependency entry to `startup.xml`:

   ```xml
   <dependency>
       <groupId>org.humanistika.exist.index.algolia</groupId>
       <artifactId>exist-algolia-index</artifactId>
       <version>VERSION</version>
       <relativePath>exist-algolia-index-assembly-VERSION.jar</relativePath>
   </dependency>
   ```

4. Restart eXist.

Configure [collection.xconf](configuration.md) before the [first backfill](indexing.md). Check [indexing status](operations.md) after the backfill.
