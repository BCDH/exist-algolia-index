package org.humanistika.exist.index.algolia

import akka.actor.{Actor, ActorSystem, Props, Status}
import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.commons.codec.binary.Base32
import org.exist.dom.persistent.{AttrImpl, ElementImpl}
import org.exist.indexing.{AbstractStreamListener, IndexWorker}
import org.exist.storage.NodePath
import org.exist.storage.txn.Txn
import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import org.exist.storage.{BrokerPool, DBBroker}
import org.exist.xmldb.XmldbURI
import org.humanistika.exist.index.algolia.backend.IncrementalIndexingManagerActor.{ConfigureIndex, DeliverChanges}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files,Path}
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentLinkedQueue
import javax.xml.parsers.DocumentBuilderFactory
import offline.batch.NativeBench
import scala.jdk.CollectionConverters._
import scala.util.Using

final class BatchFakeSink extends NativeBench.Hook {
  private val mapper = new ObjectMapper
  private val base32 = new Base32
  private val inbox = new ConcurrentLinkedQueue[(String, Vector[String], Vector[String], Vector[String])]()
  private val unexpected = new ConcurrentLinkedQueue[String]()
  private var index: AlgoliaIndex = _
  private val cp = XmldbURI.create("/db/apps/raskovnik-data/data/VSK.SR")
  private val uri = cp.append("VSK.SR.pcified.xml").toString
  private val tei = "http://www.tei-c.org/ns/1.0"
  private val xml = "http://www.w3.org/XML/1998/namespace"
  private val entryEvents = new AtomicInteger
  private val rootEvents = new AtomicInteger
  private val entryIds = ConcurrentHashMap.newKeySet[String]()
  private val observerId = "benchmark-native-scope"
  @volatile private var observing = false

  private def observer: IndexWorker = {
    var worker: IndexWorker = null
    val stream = new AbstractStreamListener {
      override def getWorker: IndexWorker = worker
      override def startElement(txn: Txn, el: ElementImpl, path: NodePath): Unit = {
        val q = el.getQName
        if (observing && el.getOwnerDocument.getURI.toString == uri && q.getNamespaceURI == tei) {
          if (q.getLocalPart == "entryFree") entryEvents.incrementAndGet()
          if (q.getLocalPart == "TEI") rootEvents.incrementAndGet()
        }
        super.startElement(txn, el, path)
      }
      override def attribute(txn: Txn, attr: AttrImpl, path: NodePath): Unit = {
        val q = attr.getQName
        val owner = path.getLastComponent
        if (observing && attr.getOwnerDocument.getURI.toString == uri && owner != null &&
            owner.getNamespaceURI == tei && owner.getLocalPart == "entryFree" &&
            q.getNamespaceURI == xml && q.getLocalPart == "id") entryIds.add(attr.getValue)
        super.attribute(txn, attr, path)
      }
    }
    worker = Proxy.newProxyInstance(getClass.getClassLoader, Array(classOf[IndexWorker]), new InvocationHandler {
      override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = method.getName match {
        case "getIndexId" | "getIndexName" => observerId
        case "getListener" => stream
        case "checkIndex" => java.lang.Boolean.FALSE
        case "getReindexRoot" => null
        case _ => null
      }
    }).asInstanceOf[IndexWorker]
    worker
  }

  private final class Sink extends Actor {
    private def id(p: Path): String = new String(base32.decode(p.getFileName.toString.stripSuffix(".json")), UTF_8)
    def receive: Receive = {
      case _: AlgoliaIndex.Authentication => ()
      case _: ConfigureIndex => ()
      case DeliverChanges(name, changes) =>
        inbox.add((name, changes.additions.map(x => id(x.path)).toVector,
          changes.updates.map(x => id(x.path)).toVector, changes.deletions.toVector))
        sender() ! Status.Success(())
      case other =>
        val name = other.getClass.getName
        unexpected.add(name)
        sender() ! Status.Failure(new IllegalStateException(s"unexpected fake sink message $name"))
    }
  }

  override def install(pool: BrokerPool, data: Path): Unit = {
    require(System.getProperty("benchmark.fake.algolia") == "true")
    val actor = ActorSystem("offline-batch-fake")
    index = new AlgoliaIndex(Some(actor), Some(actor.actorOf(Props(new Sink))), testCommittedJobs = true)
    val module = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument().createElement("module")
    module.setAttribute("id", "algolia-index")
    module.setAttribute("application-id", "offline-batch-benchmark")
    module.setAttribute("admin-api-key", "not-a-credential")
    index.configure(pool, data, module)
    pool.getIndexManager.registerIndex(index)
  }

  override def attach(b: DBBroker): Unit = {
    val field = b.getIndexController.getClass.getDeclaredField("indexWorkers")
    field.setAccessible(true)
    val workers = field.get(b.getIndexController).asInstanceOf[java.util.Map[String,IndexWorker]]
    require(workers.size() >= 3, "missing native workers")
    if (!workers.containsKey(AlgoliaIndex.ID)) workers.put(AlgoliaIndex.ID, index.getWorker(b))
    if (!workers.containsKey(observerId)) workers.put(observerId, observer)
  }

  override def ready(pool: BrokerPool): Unit =
    Using.resource(pool.get(java.util.Optional.of(pool.getSecurityManager.getSystemSubject))) { b =>
      attach(b)
      val c=b.getCollection(cp)
      require(c != null && c.getIndexConfiguration(b).getCustomIndexSpec(AlgoliaIndex.ID) != null,
        "Algolia rules not loaded in isolated fixture")
      observing = true
    }

  private def hash(b: Array[Byte]) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b))
  private def paths(d: Path): Vector[Path] =
    if (!Files.isDirectory(d)) Vector.empty else Using.resource(Files.walk(d))(_.iterator().asScala.toVector)

  override def waitForDrain(data: Path, output: Path, start: Long, commit: Long): Unit = {
    val local = data.resolve("algolia-index")
    val names = local.resolve("requests")
    val limit = System.nanoTime() + 1200L * 1000000000L
    def waiting = paths(names).count(p => p.getFileName.toString.endsWith(".json"))
    observing = false
    val queued = waiting
    while (waiting > 0 && System.nanoTime() < limit) Thread.sleep(25)
    require(waiting == 0, "fake sink queue did not drain before deadline")
    val end = System.nanoTime()
    println(s"FAKE_DRAIN_SECONDS ${(end-start)/1e9} QUEUED_AT_COMMIT $queued")
    require(unexpected.isEmpty, s"unexpected fake sink messages: ${unexpected.asScala.mkString(", ")}")
    val delivered = inbox.iterator().asScala.toVector
    require(delivered.size == 1, s"expected one confirmed fake delivery, got ${delivered.size}")
    val confirmed = paths(local.resolve("document-jobs")).filter(_.getFileName.toString == "confirmed.json")
    require(confirmed.size == 1, s"expected one confirmed document, got ${confirmed.size}")
    val snaps = mapper.readTree(confirmed.head.toFile).path("snapshots").elements().asScala.toVector
    require(snaps.nonEmpty)
    val digestRows = snaps.flatMap { snap =>
      val name = snap.path("index").asText()
      val dest = local.resolve("indexes").resolve(snap.path("destination").asText())
      val files = paths(dest).filter(_.getFileName.toString.endsWith(".json"))
      require(files.size == snap.path("objects").asInt())
      files.map { file =>
        val bytes = Files.readAllBytes(file)
        val id = new String(base32.decode(file.getFileName.toString.stripSuffix(".json")), UTF_8)
        s"$name\t$id\t${hash(bytes)}"
      }
    }.sorted
    val rows = mapper.createObjectNode()
    rows.put("commit_seconds",(commit-start)/1e9)
      .put("commit_plus_drain_seconds",(end-start)/1e9)
      .put("queued_at_commit",queued)
      .put("native_entry_events",entryEvents.get())
      .put("native_root_events",rootEvents.get())
      .put("records",digestRows.size)
      .put("snapshot_sha256",hash(digestRows.mkString("\n").getBytes(UTF_8)))
    val seen = rows.putArray("native_entry_ids")
    entryIds.asScala.toVector.sorted.foreach(id => seen.add(id))
    val batches=rows.putArray("batches")
    delivered.foreach { case (name,add,upd,del) =>
      val batch=batches.addObject().put("index",name)
      Seq("additions" -> add, "updates" -> upd, "deletions" -> del).foreach { case (k,ids) =>
        val a=batch.putArray(k)
        ids.sorted.foreach(s => a.add(s))
      }
    }
    mapper.writerWithDefaultPrettyPrinter().writeValue(output.resolveSibling(output.getFileName.toString+".fake.json").toFile,rows)
  }
}
