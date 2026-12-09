package offline.batch;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.exist.collections.CollectionConfiguration;
import org.exist.storage.BrokerPool;
import org.exist.storage.DBBroker;
import org.exist.storage.journal.Journal;
import org.exist.util.Configuration;
import org.exist.util.FileInputSource;
import org.exist.util.MimeType;
import org.exist.xmldb.XmldbURI;
import org.exist.xquery.CompiledXQuery;
import org.exist.xquery.XQueryContext;
import org.exist.xquery.value.Sequence;
import org.exist.xquery.value.StringValue;

public final class NativeBench {
    static final XmldbURI COLL = XmldbURI.create("/db/apps/raskovnik-data/data/VSK.SR");
    static final XmldbURI RESOURCE = XmldbURI.create("VSK.SR.pcified.xml");
    static final String URI = COLL.append(RESOURCE).toString();
    private static Hook hook;

    public interface Hook {
        void install(BrokerPool pool, Path data) throws Exception;
        void attach(DBBroker b) throws Exception;
        void ready(BrokerPool pool) throws Exception;
        void waitForDrain(Path data, Path output, long start, long commit) throws Exception;
    }

    static DBBroker broker(BrokerPool pool) throws Exception {
        DBBroker b = pool.get(Optional.of(pool.getSecurityManager().getSystemSubject()));
        if (hook != null) {
            try { hook.attach(b); } catch (Exception e) { b.close(); throw e; }
        }
        return b;
    }

    static void store(BrokerPool pool, XmldbURI path, XmldbURI id, Path source, boolean setup) throws Exception {
        try (var broker = broker(pool); var txn = pool.getTransactionManager().beginTransaction();
             var coll = setup ? broker.getOrCreateCollection(txn, path) : broker.openCollection(path, org.exist.storage.lock.Lock.LockMode.WRITE_LOCK);
             var file = new FileInputSource(source)) {
            if (coll == null) throw new IllegalStateException("missing collection " + path);
            if (setup) broker.saveCollection(txn, coll);
            broker.storeDocument(txn, id, file, MimeType.XML_TYPE, coll);
            txn.commit();
        }
    }

    static String readQuery(Path path) throws Exception {
        return Files.readString(path);
    }

    static void bind(XQueryContext ctx, String name, String value) throws Exception {
        ctx.declareVariable(name, new StringValue(value));
    }

    static XQueryContext context(BrokerPool pool, Path root) throws Exception {
        var ctx = new XQueryContext(pool);
        ctx.setStaticallyKnownDocuments(new XmldbURI[]{COLL.append(RESOURCE)});
        Path f = root.resolve("fixtures");
        bind(ctx, "uri", URI);
        bind(ctx, "id", Files.readString(f.resolve("entry-id.txt")).strip());
        return ctx;
    }

    static String runQuery(BrokerPool pool, XQueryContext ctx, String query) throws Exception {
        try (var b = broker(pool)) {
            CompiledXQuery compiled = pool.getXQueryService().compile(ctx, query);
            Sequence out = pool.getXQueryService().execute(b, compiled, Sequence.EMPTY_SEQUENCE);
            return out.isEmpty() ? "" : out.getStringValue();
        } finally {
            ctx.runCleanupTasks(x -> true);
        }
    }

    static void patch(BrokerPool pool, Path root, String xml) throws Exception {
        var ctx = context(pool, root);
        bind(ctx, "fragment", xml);
        try (var b = broker(pool); var txn = pool.getTransactionManager().beginTransaction()) {
            runQuery(pool, ctx, readQuery(root.resolve("replace-batch.xq")));
            txn.commit();
        }
    }

    static String probe(BrokerPool pool, Path root) throws Exception {
        var ctx = context(pool, root);
        Path f = root.resolve("fixtures");
        bind(ctx, "old-norm", Files.readString(f.resolve("old-norm.txt")).strip());
        bind(ctx, "neighbor-ids", Files.readString(f.resolve("neighbors.txt")));
        return runQuery(pool, ctx, readQuery(root.resolve("probe.xq")));
    }

    static void checkFixture(Path root, Path data, Path input, Path output) throws Exception {
        if (!root.getFileName().toString().startsWith("raskovnik-vsk-bench.")
                || !Files.isRegularFile(root.resolve("benchmark.json"))
                || !data.getParent().toRealPath().equals(root.resolve("data"))
                || Files.isSymbolicLink(data)
                || !output.getParent().toRealPath().equals(root.resolve("results"))
                || Files.exists(output)
                || !input.toRealPath().getParent().equals(root.resolve("fixtures"))) {
            throw new IllegalArgumentException("run only in the prepared VSK benchmark scratch tree");
        }
        var config = Files.readString(root.resolve("exist-conf.xml")).toLowerCase(Locale.ROOT);
        if (config.contains("algolia") || !Boolean.getBoolean("benchmark.fake.algolia")) {
            throw new IllegalStateException("the disposable runtime requires the injected fake sink");
        }
        hook = (Hook) Class.forName("org.humanistika.exist.index.algolia.BatchFakeSink").getConstructor().newInstance();
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5) throw new IllegalArgumentException("usage: root seed|full|patch data input output");
        Path root = Path.of(args[0]).toRealPath();
        String action = args[1];
        Path data = Path.of(args[2]).toAbsolutePath().normalize();
        Path input = Path.of(args[3]).toAbsolutePath();
        Path output = Path.of(args[4]).toAbsolutePath().normalize();
        if (!action.equals("seed") && !action.equals("patch") && !action.equals("full")) throw new IllegalArgumentException(action);
        checkFixture(root, data, input, output);
        Files.createDirectories(data);
        System.setProperty("exist.autodeploy", "off");
        var conf = new Configuration(root.resolve("exist-conf.xml").toString());
        conf.setProperty(BrokerPool.PROPERTY_DATA_DIR, data);
        conf.setProperty(Journal.PROPERTY_RECOVERY_JOURNAL_DIR, data);
        String name = "native-bench-" + UUID.randomUUID();
        BrokerPool.configure(name, 1, 5, conf, Optional.empty());
        var pool = BrokerPool.getInstance(name);
        try {
            for (String index : new String[]{"lucene-index", "range-index", "ngram-index"}) {
                if (pool.getIndexManager().getIndexByName(index) == null) throw new IllegalStateException("missing native index " + index);
            }
            hook.install(pool, data);
            store(pool, XmldbURI.CONFIG_COLLECTION_URI.append(COLL),
                    CollectionConfiguration.DEFAULT_COLLECTION_CONFIG_FILE_URI,
                    root.resolve("fixtures/released-collection.xconf"), true);
            if (!action.equals("seed")) hook.ready(pool);
            String fragment = action.equals("patch") ? Files.readString(input) : null;
            long start = System.nanoTime();
            if (action.equals("patch")) patch(pool, root, fragment);
            else store(pool, COLL, RESOURCE, input, action.equals("seed"));
            long commit = System.nanoTime();
            double elapsed = (commit - start) / 1e9;
            System.out.printf(Locale.ROOT, "NATIVE_TIMING %.9f%n", elapsed);
            hook.waitForDrain(data, output, start, commit);
            Files.writeString(output, probe(pool, root));
        } finally {
            pool.shutdown();
        }
    }
}
