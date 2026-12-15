// This file is part of exist-algolia-index. See LICENSE for the GNU GPL version 3 text.

package org.humanistika.exist.index.algolia.backend

import akka.actor.ActorRef
import akka.pattern.ask
import akka.util.Timeout
import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}
import grizzled.slf4j.Logger
import org.apache.commons.codec.binary.{Base32, Hex}
import org.exist.dom.persistent.{AbstractCharacterData, AttrImpl, DocumentImpl, ElementImpl, IStoredNode}
import org.exist.storage.{DBBroker, NodePath}
import org.exist.storage.dom.INodeIterator
import org.w3c.dom.Node
import org.exist.indexing.StreamListener.ReindexMode
import org.exist.storage.lock.Lock.LockMode
import org.exist.storage.serializers.EXistOutputKeys
import org.exist.storage.txn.{Txn, TxnListener}
import org.exist.util.FileUtils
import org.exist.xmldb.XmldbURI
import org.exist_db.collection_config._1.Algolia
import org.humanistika.exist.index.algolia._
import org.humanistika.exist.index.algolia.backend.IncrementalIndexingManagerActor._
import org.humanistika.exist.index.algolia.backend.IndexLocalStoreDocumentActor.{Changes, getLatestTimestampDir}

import java.io.{OutputStream, OutputStreamWriter}
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths, StandardCopyOption, StandardOpenOption}
import java.security.{DigestOutputStream, MessageDigest}
import java.util.{Optional, UUID}
import java.util.concurrent.{Executors, TimeUnit}
import jakarta.xml.bind.JAXBContext
import javax.xml.transform.OutputKeys
import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Using
import scala.util.control.NonFatal

/** The queue records source identities and immutable batches separately. A delivery
  * retry uses the exact same additions and deletions even if the XML changed again.
  */
private[algolia] final class DocumentIndexJobs(index: AlgoliaIndex, dataDir: Path, applicationId: String, manager: ActorRef)
  extends AutoCloseable {
  private val logger = Logger(classOf[DocumentIndexJobs])
  private val mapper = new ObjectMapper
  private val stateRoot = dataDir.resolve("algolia-index").resolve("document-jobs").resolve(hash(applicationId))
  private val requests = Files.createDirectories(dataDir.resolve("algolia-index").resolve("requests").resolve(hash(applicationId)))
  private val jobs = Files.createDirectories(stateRoot.resolve("resources"))
  private val forceRequests = Files.createDirectories(dataDir.resolve("algolia-index").resolve("force-extraction"))
  private val indexes = dataDir.resolve("algolia-index").resolve("indexes")
  private val encoder = new Base32()
  private val configBinding = JAXBContext.newInstance(classOf[Algolia].getPackage.getName)
  private lazy val projectionVersion = Option(index.getClass.getProtectionDomain.getCodeSource)
    .map(source => Paths.get(source.getLocation.toURI)).filter(Files.isRegularFile(_))
    .map { jar =>
      digest { output =>
        Using.resource(Files.newInputStream(jar)) { input =>
          val buffer = new Array[Byte](8192)
          Iterator.continually(input.read(buffer)).takeWhile(_ != -1).foreach(output.write(buffer, 0, _))
        }
      }
    }.getOrElse("development")
  private val executor = Executors.newSingleThreadScheduledExecutor { runnable =>
    val thread = new Thread(runnable, "algolia-committed-documents")
    thread.setDaemon(true)
    thread
  }
  private val uncommitted = new java.util.concurrent.ConcurrentHashMap[Path, Boolean]()

  def start(): Unit =
    executor.scheduleWithFixedDelay(() => drain(), 1, 2, TimeUnit.SECONDS)

  private case class Queued(path: Path, removed: Vector[RemoveForDocument])
  private val liveRequests = mutable.Map.empty[(Long, String), Queued]

  private def saveRequest(path: Path, uri: String, removed: Seq[RemoveForDocument]): Unit = {
    val entry = mapper.createObjectNode().put("uri", uri)
    val deletions = entry.putArray("removed")
    removed.foreach { operation =>
      val deletion = deletions.addObject().put("index", operation.indexName).put("document", operation.documentId)
      operation.userSpecifiedDocumentId.foreach(deletion.put("externalId", _))
    }
    save(path, entry)
  }

  def submit(transaction: Txn, uri: String, removed: Seq[RemoveForDocument]): Unit = synchronized {
    val key = transaction.getId -> uri
    liveRequests.get(key) match {
      case Some(existing) =>
        val combined = (existing.removed ++ removed).distinct
        if (combined != existing.removed) {
          saveRequest(existing.path, uri, combined)
          liveRequests.update(key, existing.copy(removed = combined))
        }
      case None =>
        val request = requests.resolve(UUID.randomUUID().toString + ".json")
        val removals = removed.toVector.distinct
        uncommitted.put(request, true)
        try {
          saveRequest(request, uri, removals)
          liveRequests.update(key, Queued(request, removals))
          transaction.registerListener(new TxnListener {
            override def commit(): Unit = DocumentIndexJobs.this.synchronized {
              liveRequests.remove(key)
              uncommitted.remove(request)
            }
            override def abort(): Unit = DocumentIndexJobs.this.synchronized {
              liveRequests.remove(key)
              try {
                Files.deleteIfExists(request)
                uncommitted.remove(request)
              } catch {
                case NonFatal(error) => logger.error(s"Could not clear the aborted request for $uri", error)
              }
            }
          })
        } catch {
          case NonFatal(error) =>
            liveRequests.remove(key)
            try {
              Files.deleteIfExists(request)
              uncommitted.remove(request)
            } catch {
              case NonFatal(cleanupError) => error.addSuppressed(cleanupError)
            }
            throw error
        }
    }
  }

  override def close(): Unit = {
    executor.shutdownNow()
    executor.awaitTermination(30, TimeUnit.SECONDS)
  }

  private def hash(value: String): String =
    Hex.encodeHexString(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)))

  private def digest(write: OutputStream => Unit): String = {
    val md = MessageDigest.getInstance("SHA-256")
    val output = new DigestOutputStream(new OutputStream {
      override def write(value: Int): Unit = ()
      override def write(buffer: Array[Byte], offset: Int, length: Int): Unit = ()
    }, md)
    write(output)
    Hex.encodeHexString(md.digest())
  }

  private def children(directory: Path): Vector[Path] =
    if (!Files.isDirectory(directory)) Vector.empty
    else Using.resource(Files.list(directory))(_.iterator().asScala.toVector)

  private def save(path: Path, json: JsonNode): Unit = {
    val tmp = Files.createTempFile(path.getParent, ".state-", ".tmp")
    try {
      mapper.writeValue(tmp.toFile, json)
      Using.resource(FileChannel.open(tmp, StandardOpenOption.WRITE))(_.force(true))
      Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally Files.deleteIfExists(tmp)
  }

  private def load(path: Path): Option[JsonNode] =
    Option.when(Files.isRegularFile(path))(mapper.readTree(path.toFile))

  private def drain(): Unit = {
    try {
      children(requests).filter(path => path.toString.endsWith(".json") && !uncommitted.containsKey(path))
        .groupBy(path => load(path).map(_.path("uri").asText()).getOrElse(""))
        .foreach { case (uri, paths) =>
          try {
            if (uri.nonEmpty) process(uri, paths.flatMap(path => load(path).toVector.flatMap(_.path("removed").elements().asScala)))
            paths.foreach(Files.deleteIfExists)
          } catch {
            case NonFatal(error) => logger.error(s"Algolia indexing remains pending for $uri", error)
          }
        }
    } catch {
      case NonFatal(error) => logger.error("Could not read the Algolia document queue", error)
    }
  }

  private def forceVersion(uri: String): String = children(forceRequests).filter(Files.isRegularFile(_))
    .flatMap { path =>
      val lines = Files.readAllLines(path, UTF_8).asScala
      Option.when(lines.size == 2 && uri.startsWith(lines.head.stripSuffix("/") + "/"))(lines(1))
    }.sorted.mkString("|")

  private def process(uri: String, removals: Seq[JsonNode]): Unit = {
    val resource = jobs.resolve(hash(uri))
    val pending = resource.resolve("pending.json")
    val confirmed = resource.resolve("confirmed.json")
    val resuming = Files.isRegularFile(pending)
    var xmlAbsent = false
    def next(): Option[JsonNode] = {
      val pool = index.getBrokerPool
      Using.resource(pool.get(Optional.of(pool.getSecurityManager.getSystemSubject))) { broker =>
        val locked = broker.getXMLResource(XmldbURI.create(uri), LockMode.READ_LOCK)
        if (locked == null) {
          xmlAbsent = true
          None
        } else Using.resource(locked) { documentLock =>
          val document = documentLock.getDocument
          // A binary may have replaced XML since submission. Check before
          // replaying pending additions, while retaining any XML cleanup.
          if (document.getResourceType != DocumentImpl.XML_FILE) {
            xmlAbsent = true
            None
          } else load(pending).orElse {
            prepareIfChanged(uri, resource, confirmed, pending, broker, document)
          }
        }
      }
    }
    // Send batches after releasing the read lock on the XML document.
    next().foreach(deliver(resource, _, confirmed, pending))
    if (resuming && !xmlAbsent) next().foreach(deliver(resource, _, confirmed, pending))
    if (xmlAbsent) deleteMissingResource(uri, resource, confirmed, pending, removals)
  }

  private def prepareIfChanged(uri: String, resource: Path, confirmed: Path, pending: Path,
                               broker: DBBroker, document: DocumentImpl): Option[JsonNode] = {
    val worker = new AlgoliaIndexWorker(index, broker, null, manager)
    worker.setDocument(document, ReindexMode.STORE)
    worker.getConfig.flatMap { config =>
      val serializer = broker.borrowSerializer()
      val xml = try {
        serializer.setProperty(OutputKeys.INDENT, "no")
        serializer.setProperty(EXistOutputKeys.EXPAND_XINCLUDES, "no")
        serializer.setProperty(EXistOutputKeys.PROCESS_XSL_PI, "no")
        digest { output =>
          val writer = new OutputStreamWriter(output, UTF_8)
          serializer.serialize(document, writer)
          writer.flush()
        }
      } finally broker.returnSerializer(serializer)
      val rules = digest(output => configBinding.createMarshaller().marshal(config, output))
      val identity = hash(s"1|$projectionVersion|${document.getCollection.getId}|${document.getDocId}|$xml|$rules|${forceVersion(uri)}")
      val latest = load(confirmed)
      val canSkip = latest.exists(saved => saved.path("fingerprint").asText() == identity &&
        saved.path("snapshots").elements().asScala.forall { snapshot =>
          val directory = indexes.resolve(snapshot.path("destination").asText())
          getLatestTimestampDir(directory.getParent).contains(directory) &&
            jsonFiles(directory).size == snapshot.path("objects").asInt(-1)
        })
      if (canSkip) {
        logger.info(s"Skipping Algolia extraction for unchanged resource $uri")
        None
      } else {
        val snapshots = prepare(resource, worker, broker, document.getDocumentElement.asInstanceOf[ElementImpl], latest, identity)
        save(pending, snapshots)
        Some(snapshots)
      }
    }
  }

  private def deleteMissingResource(uri: String, resource: Path, confirmed: Path, pending: Path, removals: Seq[JsonNode]): Unit = {
    val states = Vector(pending, confirmed).flatMap(load)
    val collection = uri.substring(0, uri.lastIndexOf('/'))
    val indexed = states.flatMap { state =>
      state.path("snapshots").elements().asScala.map(snapshot => (state, snapshot))
    }.groupBy(_._2.path("index").asText())
    implicit val timeout: Timeout = Timeout(15.minutes)
    indexed.foreach { case (name, snapshots) =>
      val objectIds = snapshots.flatMap { case (state, snapshot) =>
        val staged = resource.resolve(state.path("generation").asText()).resolve(snapshot.path("staged").asText())
        val destination = indexes.resolve(snapshot.path("destination").asText())
        records(staged).keys ++ records(destination).keys
      }.distinct
      Await.result(manager ? DeliverChanges(name,
        Changes(snapshots.head._1.path("document").asInt(), Seq.empty, Seq.empty, objectIds, collectionPath = Some(collection))), timeout.duration)
      snapshots.map { case (_, snapshot) => indexes.resolve(snapshot.path("destination").asText()).getParent }
        .distinct.foreach(FileUtils.delete)
    }
    for (removal <- removals if !indexed.contains(removal.path("index").asText())) {
      val deletion = RemoveForDocument(removal.path("index").asText(), removal.path("document").asInt(),
        Option(removal.get("externalId")).map(_.asText()), None)
      Await.result(manager ? DeliverDocumentDeletion(deletion), timeout.duration)
      FileUtils.delete(indexes.resolve(deletion.indexName).resolve(deletion.userSpecifiedDocumentId.map(encode).getOrElse(deletion.documentId.toString)))
    }
    states.foreach(state => FileUtils.deleteQuietly(resource.resolve(state.path("generation").asText())))
    Files.deleteIfExists(pending)
    Files.deleteIfExists(confirmed)
  }

  private def encode(value: String): String = encoder.encodeAsString(value.getBytes(UTF_8))

  private def prepare(resource: Path, worker: AlgoliaIndexWorker, broker: DBBroker, root: ElementImpl,
                      previous: Option[JsonNode], fingerprint: String): JsonNode = {
    val generation = UUID.randomUUID().toString
    Files.createDirectories(resource)
    val build = Files.createDirectory(resource.resolve(generation))
    val document = worker.getDocument
    val collection = document.getCollection.getURI.getCollectionPath
    val batch = mapper.createObjectNode().put("generation", generation).put("fingerprint", fingerprint)
      .put("collection", collection).put("document", document.getDocId)
    val snapshots = batch.putArray("snapshots")
    val staged = mutable.Map.empty[IndexName, Path]
    def collect(event: Any): Unit = event match {
      case StartDocument(name, _, _) =>
        staged(name) = Files.createDirectory(build.resolve(hash(name)))
      case Add(name, record) =>
        val filename = record.userSpecifiedNodeId.map(encode).orElse(record.nodeId).getOrElse("0")
        mapper.writeValue(staged(name).resolve(filename + ".json").toFile, record)
      case FinishDocument(name, id, _, documentId) =>
        val docDir = id.map(encode).getOrElse(documentId.toString)
        val parent = indexes.resolve(name).resolve(docDir)
        val prior = previous.flatMap(_.path("snapshots").elements().asScala.find(_.path("index").asText() == name))
          .map(node => indexes.resolve(node.path("destination").asText())).filter(Files.isDirectory(_))
        val baseline = prior.orElse(getLatestTimestampDir(parent))
        val timestamp = math.max(System.currentTimeMillis(), getLatestTimestampDir(parent)
          .map(_.getFileName.toString.toLong + 1).getOrElse(0L))
        val snapshot = snapshots.addObject().put("index", name)
          .put("destination", s"$name/$docDir/$timestamp").put("staged", hash(name))
          .put("objects", children(staged(name)).size)
          .put("confirmedBase", prior.isDefined)
        baseline.foreach(path => snapshot.put("base", indexes.relativize(path).toString))
      case _ => ()
    }
    try {
      val listener = new AlgoliaStreamListener(worker, broker, manager, Some(collect))
      listener.configure(worker.getConfig.get)
      Using.resource(broker.continueOrBeginTransaction()) { txn =>
        listener.startIndexDocument(txn)
        Using.resource(broker.getNodeIterator(root)) { iterator =>
          iterator.next()
          scan(txn, iterator, root, new NodePath(), listener)
        }
        listener.endIndexDocument(txn)
        txn.commit()
      }
      batch
    } catch {
      case NonFatal(error) =>
        FileUtils.deleteQuietly(build)
        throw error
    }
  }

  // Follow the stored-node order used by NativeBroker, including CDATA.
  private def scan(txn: Txn, iterator: INodeIterator, node: IStoredNode[_], path: NodePath,
                   listener: AlgoliaStreamListener): Unit = node.getNodeType match {
    case Node.ELEMENT_NODE =>
      val element = node.asInstanceOf[ElementImpl]
      path.addComponent(element.getQName)
      listener.startElement(txn, element, path)
      var remaining = element.getChildCount
      while (remaining > 0) {
        if (Thread.currentThread().isInterrupted) throw new InterruptedException()
        scan(txn, iterator, iterator.next(), path, listener)
        remaining -= 1
      }
      listener.endElement(txn, element, path)
      path.removeLastComponent()
    case Node.ATTRIBUTE_NODE => listener.attribute(txn, node.asInstanceOf[AttrImpl], path)
    case Node.TEXT_NODE | Node.CDATA_SECTION_NODE => listener.characters(txn, node.asInstanceOf[AbstractCharacterData], path)
    case _ => ()
  }

  private def jsonFiles(directory: Path): Vector[Path] =
    children(directory).filter(path => Files.isRegularFile(path) && path.toString.endsWith(".json"))

  private def records(directory: Path): Map[String, Path] =
    jsonFiles(directory)
      .map(path => readObjectId(path, mapper).getOrElse(throw new IllegalStateException(s"Missing objectID in $path")) -> path).toMap

  private def deliver(resource: Path, batch: JsonNode, confirmed: Path, pending: Path): Unit = {
    val build = resource.resolve(batch.path("generation").asText())
    val id = batch.path("document").asInt()
    val collection = batch.path("collection").asText()
    implicit val timeout: Timeout = Timeout(15.minutes)
    batch.path("snapshots").elements().asScala.foreach { snapshot =>
      val destination = indexes.resolve(snapshot.path("destination").asText())
      val staged = build.resolve(snapshot.path("staged").asText())
      val current = records(if (Files.isDirectory(staged)) staged else destination)
      val before = Option(snapshot.get("base")).map(node => records(indexes.resolve(node.asText()))).getOrElse(Map.empty)
      val changed = current.toVector.collect {
        case (objectId, file) if !snapshot.path("confirmedBase").asBoolean() ||
          !before.get(objectId).exists(previous => java.util.Arrays.equals(Files.readAllBytes(previous), Files.readAllBytes(file))) =>
          objectId -> LocalIndexableRootObject(file)
      }
      val (updates, additions) = changed.partition { case (objectId, _) => before.contains(objectId) }
      val deleted = (before.keySet -- current.keySet).toVector.sorted
      Await.result(manager ? DeliverChanges(snapshot.path("index").asText(),
        Changes(id, additions.map(_._2), updates.map(_._2), deleted, collectionPath = Some(collection))), timeout.duration)
      if (Files.isDirectory(staged)) {
        Files.createDirectories(destination.getParent)
        Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE)
      }
    }
    save(confirmed, batch)
    Files.deleteIfExists(pending)
    FileUtils.deleteQuietly(build)
  }
}
