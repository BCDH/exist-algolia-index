// This file is part of exist-algolia-index. See LICENSE for the GNU GPL version 3 text.

/*
 * Copyright (C) 2017  Belgrade Center for Digital Humanities
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.humanistika.exist.index.algolia.backend

import java.io.StringWriter
import java.nio.file.{Files, Path}
import java.util.Arrays
import java.util.stream.Collectors
import akka.actor.{Actor, ActorRef, Props}

import scala.concurrent.duration._
import com.fasterxml.jackson.databind.ObjectMapper
import org.humanistika.exist.index.algolia._
import IndexLocalStoreDocumentActor._
import IncrementalIndexingManagerActor._
import org.exist.util.FileUtils
import org.humanistika.exist.index.algolia.IndexableRootObjectJsonSerializer.{COLLECTION_PATH_FIELD_NAME, OBJECT_ID_FIELD_NAME}
import org.humanistika.exist.index.algolia.backend.IndexLocalStoreActor.FILE_SUFFIX

import scala.collection.JavaConverters._
import scala.util.{Failure, Success, Try, Using}
import cats.syntax.either._
import grizzled.slf4j.Logger
import org.apache.commons.codec.binary.Base32

object IndexLocalStoreManagerActor {
  val ACTOR_NAME = "IndexLocalStoreManager"

  private[algolia] def collectionPathMatchesTree(collectionPath: CollectionPath, candidatePath: CollectionPath): Boolean = {
    candidatePath == collectionPath || candidatePath.startsWith(s"$collectionPath/")
  }
}

/**
  * Writes copies of the JSON objects that are going to be sent to Algolia
  * to the filesystem in the following folder hierarchy
  *
  *   - algolia-index
  *     |
  *     | - indexes
  *         |
  *         | - my-index
  *             |
  *             | - document-id (base32 encoded, if user specified)
  *                 |
  *                 | - timestamp
  */
class IndexLocalStoreManagerActor(dataDir: Path, indexingStatusStore: IndexingStatusStore) extends Actor {
  def this(dataDir: Path) = this(dataDir, IndexingStatusStore.noop)

  private val indexesDir = dataDir.resolve("algolia-index").resolve("indexes")
  private var perIndexLocalStoreActors: Map[IndexName, ActorRef] = Map.empty

  override def preStart() {
    if(!Files.exists(indexesDir)) {
      Files.createDirectories(indexesDir)
    }
    super.preStart()
  }

  override def receive: Receive = {
    case startDocument @ StartDocument(indexName, _, _) =>
      val indexActor = getOrCreatePerIndexActor(indexName)
      indexActor ! startDocument

    case add @ Add(indexName, _) =>
      val indexActor = perIndexLocalStoreActors(indexName)
      indexActor ! add

    case finishDocument @ FinishDocument(indexName, _, _, _) =>
      val indexActor = perIndexLocalStoreActors(indexName)
      indexActor ! finishDocument

    case indexChanges : IndexChanges =>
      context.parent ! indexChanges

    case removeForDocument @ RemoveForDocument(indexName, _, _, _) =>
      val indexActor = getOrCreatePerIndexActor(indexName)
      indexActor ! removeForDocument

    case removeForCollection @ RemoveForCollection(indexName, _) =>
      val indexActor = getOrCreatePerIndexActor(indexName)
      indexActor ! removeForCollection

    case removedCollection: RemovedCollection =>
      context.parent ! removedCollection

    case collectionDeletesApplied: CollectionDeletesApplied =>
      perIndexLocalStoreActors.get(collectionDeletesApplied.indexName).foreach(_ ! collectionDeletesApplied)

    case FlushPendingCollectionRemovals =>
      for((_, indexActor) <- perIndexLocalStoreActors) {
        indexActor ! FlushPendingCollectionRemovals
      }

    case DropIndexes =>
      for((indexName, indexActor) <- perIndexLocalStoreActors) {
        context.stop(indexActor)
        FileUtils.delete(indexesDir.resolve(indexName))
        this.perIndexLocalStoreActors = perIndexLocalStoreActors - indexName
      }
  }

  private def getOrCreatePerIndexActor(indexName: String) : ActorRef = perIndexLocalStoreActors.getOrElse(indexName, createPerIndexLocalStoreActor(indexName))

  private def createPerIndexLocalStoreActor(indexName: String): ActorRef = {
    val perIndexActor = context.actorOf(Props(classOf[IndexLocalStoreActor], indexesDir, indexName, indexingStatusStore), indexName)
    perIndexLocalStoreActors = perIndexLocalStoreActors + (indexName -> perIndexActor)
    perIndexActor
  }
}

object IndexLocalStoreActor {
  val FILE_SUFFIX = "json"
}

class IndexLocalStoreActor(indexesDir: Path, indexName: String, indexingStatusStore: IndexingStatusStore) extends Actor {
  def this(indexesDir: Path, indexName: String) = this(indexesDir, indexName, IndexingStatusStore.noop)

  private lazy val logger = Logger(classOf[IndexLocalStoreActor])
  private val localIndexStoreDir = indexesDir.resolve(indexName)
  private var processing: Map[DocumentId, Timestamp] = Map.empty
  private var perDocumentActors: Map[DocumentId, ActorRef] = Map.empty
  private var pendingCollectionRemovals: Map[CollectionPath, Set[String]] = Map.empty

  override def preStart() {
    if(!Files.exists(localIndexStoreDir)) {
      Files.createDirectories(localIndexStoreDir)
    }
    super.preStart()
  }

  override def receive: Receive = {
    case StartDocument(_, _, documentId) =>
      val timestamp = System.currentTimeMillis
      this.processing = processing + (documentId -> timestamp)
      getOrCreatePerDocumentActor(documentId)

    case Add(_, iro @ IndexableRootObject(_, _, documentId, _, _, _, _, _)) =>
      val perDocumentActor = getOrCreatePerDocumentActor(documentId)
      val timestamp = processing(documentId)
      noteCollectionReplacementDocument(iro)
      perDocumentActor ! Write(timestamp, iro)

    case FinishDocument(_, userSpecifiedDocumentId, _, documentId) =>
      val perDocumentActor = perDocumentActors(documentId)
      val timestamp = processing(documentId)
      perDocumentActor ! FindChanges(timestamp, userSpecifiedDocumentId, documentId)

    case changes @ Changes(documentId, _, _, _, _, _) =>
      // cleanup per document actor (no longer required)
      val perDocumentActor = perDocumentActors(documentId)
      this.processing = processing - documentId
      context.stop(perDocumentActor)
      this.perDocumentActors = perDocumentActors - documentId

      // tell the IndexLocalStoreManagerActor that there are changes to index
      context.parent ! IndexChanges(indexName, changes)
    //TODO(AR) when to delete previous timestamp (after upload into Algolia)

    case RemoveForDocument(_, documentId, userSpecifiedDocumentId, userSpecifiedVisibleBy) =>
      val perDocumentActor = getOrCreatePerDocumentActor(documentId)
      val maybeTimestamp = processing.get(documentId)
      perDocumentActor ! RemoveDocument(documentId, userSpecifiedDocumentId, maybeTimestamp)  // perDocumentActor will stop itself!

    case RemovedDocument(documentId) =>
      val perDocumentActor = perDocumentActors(documentId)
      this.processing = processing - documentId
      context.stop(perDocumentActor)
      this.perDocumentActors = perDocumentActors - documentId  //perDocumentActor is no longer required

    case RemoveForCollection(_, collectionPath) =>
      if (!hasLocalObjectsForCollection(collectionPath)) {
        indexingStatusStore.markStaleLocalStore(indexName, collectionPath, IndexingStatusStore.COLLECTION_DELETE)
        context.parent ! RemovedCollection(indexName, collectionPath)
      }
      pendingCollectionRemovals = pendingCollectionRemovals + (collectionPath -> pendingCollectionRemovals.getOrElse(collectionPath, Set.empty))

    case FlushPendingCollectionRemovals =>
      flushPendingCollectionRemovals()

    case CollectionDeletesApplied(_, collectionPath) =>
      applyCollectionDeletes(collectionPath)
  }

  private def isEmpty(dir: Path) : Boolean = {
    Using(Files.list(dir)) { stream =>
        !stream.findFirst().isPresent
    }.get
  }

  /**
    * Gets the paths of all serialized IndexableRootObjects which are in the
    * collection or (sub-collection of) the collectionPath
    */
  private def rootObjectsByCollectionTree(timestampDir: Path, collectionPath: CollectionPath): Seq[Path] = {
    def matchesCollectionPathRoot(rootObjectPath: Path): Boolean = {
      val objectMapper = new ObjectMapper()
      Try(objectMapper.readTree(rootObjectPath.toFile)) match {
        case Success(tree) =>
          val rootObjectCollectionPath = Option(tree.get(COLLECTION_PATH_FIELD_NAME)).flatMap(node => Option(node.asText))
          rootObjectCollectionPath.exists(IndexLocalStoreManagerActor.collectionPathMatchesTree(collectionPath, _))
        case Failure(_) if !Files.exists(rootObjectPath) =>
          logger.debug(s"Skipping disappeared local-store object during collection removal scan: $rootObjectPath")
          false
        case Failure(t) =>
          throw t
      }
    }

    Using(Files.list(timestampDir)) { timestampDirStream =>
      timestampDirStream
        .filter(Files.isRegularFile(_))
        .filter(FileUtils.fileName(_).endsWith(s".$FILE_SUFFIX"))
        .filter(matchesCollectionPathRoot)
        .collect(Collectors.toList())
        .asScala.toSeq
    }.get
  }

  private def readLatestTimestampDirs(): Seq[Path] =
    if (Files.isDirectory(localIndexStoreDir)) {
      Using(Files.list(localIndexStoreDir)) { indexDirStream =>
        indexDirStream
          .filter(Files.isDirectory(_))
          .collect(Collectors.toList())
          .asScala.toSeq
          .flatMap(getLatestTimestampDir(_, None))
      }.get
    } else {
      Seq.empty
    }

  private def hasLocalObjectsForCollection(collectionPath: CollectionPath): Boolean =
    readLatestTimestampDirs().exists(timestampDir => rootObjectsByCollectionTree(timestampDir, collectionPath).nonEmpty)

  private def noteCollectionReplacementDocument(indexableRootObject: IndexableRootObject): Unit = {
    val touchedDocumentDir = filenameUsableDocumentId(indexableRootObject.userSpecifiedDocumentId, indexableRootObject.documentId)
    pendingCollectionRemovals = pendingCollectionRemovals.map {
      case (collectionPath, touchedDocuments) if IndexLocalStoreManagerActor.collectionPathMatchesTree(collectionPath, indexableRootObject.collectionPath) =>
        collectionPath -> (touchedDocuments + touchedDocumentDir)
      case other =>
        other
    }
  }

  private def filenameUsableDocumentId(userSpecifiedDocumentId: Option[String], documentId: Int): String =
    userSpecifiedDocumentId.map(base32Encode).getOrElse(documentId.toString)

  private def base32Encode(plain: String): String = {
    val base32 = new Base32()
    base32.encodeAsString(plain.getBytes(java.nio.charset.StandardCharsets.UTF_8))
  }

  private def flushPendingCollectionRemovals(): Unit = {
    import context.dispatcher

    if (pendingCollectionRemovals.isEmpty) {
      ()
    } else if (perDocumentActors.nonEmpty) {
      context.system.scheduler.scheduleOnce(1.second, self, FlushPendingCollectionRemovals)
    } else {
      val latestTimestampDirs: Seq[Path] = readLatestTimestampDirs()

      for ((collectionPath, touchedDocumentDirs) <- pendingCollectionRemovals) {
        val untouchedTimestampDirs =
          latestTimestampDirs.filterNot(path => touchedDocumentDirs.contains(path.getParent.getFileName.toString))
        val rootObjectsInRemovedCollection = untouchedTimestampDirs.flatMap(rootObjectsByCollectionTree(_, collectionPath))
        val deletions = rootObjectsInRemovedCollection.flatMap(path => readObjectId(path, new ObjectMapper())).distinct

        if (deletions.nonEmpty) {
          context.parent ! IndexChanges(indexName, Changes(0, Seq.empty, Seq.empty, deletions, collectionDeletionPath = Some(collectionPath), collectionPath = Some(collectionPath)))
        } else {
          pendingCollectionRemovals = pendingCollectionRemovals - collectionPath
          context.parent ! RemovedCollection(indexName, collectionPath)
        }
      }
    }
  }

  private def applyCollectionDeletes(collectionPath: CollectionPath): Unit = {
    val latestTimestampDirs = readLatestTimestampDirs()
    val touchedDocumentDirs = pendingCollectionRemovals.getOrElse(collectionPath, Set.empty)
    val untouchedTimestampDirs =
      latestTimestampDirs.filterNot(path => touchedDocumentDirs.contains(path.getParent.getFileName.toString))
    val rootObjectsInRemovedCollection = untouchedTimestampDirs.flatMap(rootObjectsByCollectionTree(_, collectionPath))

    for(rootObjectInRemovedCollection <- rootObjectsInRemovedCollection) {
      FileUtils.deleteQuietly(rootObjectInRemovedCollection)
    }

    for(latestTimestampDir <- untouchedTimestampDirs if isEmpty(latestTimestampDir)) {
      FileUtils.deleteQuietly(latestTimestampDir)
    }

    for(documentDir <- untouchedTimestampDirs.map(_.getParent) if isEmpty(documentDir)) {
      FileUtils.deleteQuietly(documentDir)
    }

    pendingCollectionRemovals = pendingCollectionRemovals - collectionPath
    context.parent ! RemovedCollection(indexName, collectionPath)
  }

  private def getOrCreatePerDocumentActor(documentId: DocumentId) : ActorRef = perDocumentActors.getOrElse(documentId, createPerDocumentActor(documentId))

  private def createPerDocumentActor(documentId: DocumentId): ActorRef = {
    val perDocumentActor = context.actorOf(Props(classOf[IndexLocalStoreDocumentActor], localIndexStoreDir, documentId), s"doc-$documentId")
    perDocumentActors = perDocumentActors + (documentId -> perDocumentActor)
    perDocumentActor
  }
}

object IndexLocalStoreDocumentActor {
  val mapper = new ObjectMapper
  case class Write(timestamp: Timestamp, indexableRootObject: IndexableRootObject)
  case class FindChanges(timestamp: Timestamp, userSpecifiedDocumentId: Option[String], documentId: DocumentId)
  case class Changes(documentId: DocumentId, additions: Seq[LocalIndexableRootObject], updates: Seq[LocalIndexableRootObject], deletions: Seq[objectID], collectionDeletionPath: Option[CollectionPath] = None, collectionPath: Option[CollectionPath] = None)
  case class RemoveDocument(documentId: DocumentId, userSpecifiedDocumnentId: Option[String], maybeTimestamp: Option[Timestamp])
  case class RemovedDocument(documentId: DocumentId)

  private[algolia] def sameChecksum(prev: Either[Throwable, Array[Byte]], current: Either[Throwable, Array[Byte]]): Either[Seq[Throwable], Boolean] = {
    (prev, current) match {
      case (Right(prevBytes), Right(currentBytes)) =>
        Right(Arrays.equals(prevBytes, currentBytes))
      case (Left(prevError), Left(currentError)) =>
        Left(Seq(prevError, currentError))
      case (Left(prevError), _) =>
        Left(Seq(prevError))
      case (_, Left(currentError)) =>
        Left(Seq(currentError))
    }
  }

  /**
    * Finds the latest timestamp dir inside the given dir
    *
    * @param dir The dir to search for timestamp dirs
    * @param lt Optionally a timestamp that the latest timestamp dir must be less than
    */
  def getLatestTimestampDir(dir: Path, lt: Option[Timestamp] = None): Option[Path] = {
    def timestampFromPath(p: Path): Option[Timestamp] = Try(p.getFileName.toString.toLong).toOption

    if (!Files.isDirectory(dir)) {
      None
    } else {
      Using(Files.list(dir)) { stream =>
        stream
          .filter(Files.isDirectory(_))
          .collect(Collectors.toList())
          .asScala
          .flatMap(path => timestampFromPath(path).map(_ -> path))
          .filter { case (timestamp, _) => lt.forall(timestamp < _) }
      }.get
        .sortBy { case (timestamp, _) => -timestamp }
        .headOption
        .map(_._2)
    }
  }
}

/**
  * Note when using userSpecifiedDocumentIds or userSpecifiedNodeIds
  * the ids will be base32 encoded to ensure that the filenames
  * are correct on case-insensitive filesystems such as Mac HFS+
  */
class IndexLocalStoreDocumentActor(indexDir: Path, documentId: DocumentId) extends Actor {
  private lazy val logger = Logger(classOf[IndexLocalStoreDocumentActor])
  private def readCollectionPath(path: Path): Option[CollectionPath] =
    Try(mapper.readTree(path.toFile))
      .toOption
      .flatMap(tree => Option(tree.get(COLLECTION_PATH_FIELD_NAME)).map(_.asText()))

  private def inferCollectionPathFromDir(dir: Path): Option[CollectionPath] =
    listFiles(dir).toOption.flatMap(_.iterator.flatMap(readCollectionPath).toSeq.headOption)

  override def receive: Receive = {
    case Write(timestamp, indexableRootObject) =>
      val documentDirName = filenameUsableDocumentId(indexableRootObject.userSpecifiedDocumentId, indexableRootObject.documentId)
      val dir = getTimestampDir(documentDirName, timestamp)
      if (!Files.exists(dir)) {
        Files.createDirectories(dir)
      }

      val nodeIdFilename = filenameUsableNodeId(indexableRootObject.userSpecifiedNodeId, indexableRootObject.nodeId)
      val file = dir.resolve(s"${nodeIdFilename}.$FILE_SUFFIX")

      Using(Files.newBufferedWriter(file)) { writer =>
          writer.write(serializeJson(indexableRootObject))
      } match {
        case Success(_) =>
          if (logger.isTraceEnabled) {
            logger.trace(s"Stored JSON rootObject '${file}' for (collectionPath=${indexableRootObject.collectionPath}, docId=${indexableRootObject.documentId}, userSpecificDocId=${indexableRootObject.userSpecifiedDocumentId}, nodeId=${indexableRootObject.nodeId}, userSpecificNodeId=${indexableRootObject.userSpecifiedNodeId}): ${indexDir.getFileName}")
          }
        case Failure(t) => throw t    //TODO(AR) do some better error handling
      }

    case FindChanges(timestamp, userSpecifiedDocumentId, documentId) =>
      val documentDirName = filenameUsableDocumentId(userSpecifiedDocumentId, documentId)
      val dir = getTimestampDir(documentDirName, timestamp)
      val prevDir = findPreviousDir(dir)

      prevDir match {
        case Some(prev) =>
          // compares the previous version with this version and sends the changes
          diff(prev, dir) match {
            case Right((additions, updates, deletions)) =>
              val collectionPath = additions.headOption.flatMap(root => readCollectionPath(root.path))
                .orElse(updates.headOption.flatMap(root => readCollectionPath(root.path)))
                .orElse(inferCollectionPathFromDir(dir))
                .orElse(inferCollectionPathFromDir(prev))

              if (additions.nonEmpty || updates.nonEmpty || deletions.nonEmpty) {
                sender ! Changes(documentId, additions, updates, deletions, collectionPath = collectionPath)
              } else {
                if(logger.isTraceEnabled) {
                  logger.trace(s"No changes found between: ${prev.toAbsolutePath.toString} and ${dir.toAbsolutePath.toString}")
                }
                sender ! Changes(documentId, Seq.empty, Seq.empty, Seq.empty, collectionPath = collectionPath)
              }

            case Left(ts) =>
              throw ts.head  //TODO(AR) do some better error handling
          }

        case None =>
          // no previous version, so everything is an addition
          listFiles(dir) match {
            case Right(uploadable) =>
              sender ! Changes(documentId, uploadable.map(LocalIndexableRootObject(_)), Seq.empty, Seq.empty, collectionPath = uploadable.iterator.flatMap(readCollectionPath).toSeq.headOption)

            case Left(ts) =>
              throw ts.head  //TODO(AR) do some better error handling
          }
      }

    case RemoveDocument(documentId, userSpecifiedDocumentId, maybeTimestamp) =>
      val documentDirName = filenameUsableDocumentId(userSpecifiedDocumentId, documentId)
      val maybeDocTimestampDir = maybeTimestamp.map(getTimestampDir(documentDirName, _)).orElse(getLatestTimestampDir(getDocDir(documentDirName), None))

      maybeDocTimestampDir match {
        case Some(docTimestampDir) if Files.isDirectory(docTimestampDir) =>
          // we now have the latest timestamp dir for the documentId
          if(FileUtils.deleteQuietly(docTimestampDir)) {
            if (logger.isTraceEnabled) {
              logger.trace(s"Removed JSON rootObjects '${docTimestampDir}' for (docId=${documentId}, userSpecificDocId=${userSpecifiedDocumentId}): ${indexDir.getFileName}")
            }
            context.parent ! RemovedDocument(documentId)
          } else {
            throw new IllegalStateException(s"Unable to remove for document (docId=${documentId}, userSpecificDocId=${userSpecifiedDocumentId}) at timestamp: $maybeTimestamp, path: $docTimestampDir")
          }

        case Some(docTimestampDir) =>
          logger.debug(s"Skipping remove for document (docId=${documentId}, userSpecificDocId=${userSpecifiedDocumentId}) because timestamp dir is already absent: $docTimestampDir")
          context.parent ! RemovedDocument(documentId)

        case None =>
          logger.debug(s"Skipping remove for document (docId=${documentId}, userSpecificDocId=${userSpecifiedDocumentId}) because no timestamp dir exists at timestamp: $maybeTimestamp")
          context.parent ! RemovedDocument(documentId)
      }


  }


  type Addition = LocalIndexableRootObject
  type Update = LocalIndexableRootObject
  type Removal = objectID

  /**
   * The diff is calculated as follows:
   *
   * 1) If a file exists in prev but not current, then it is a removal
   *
   * 2) If a file exists in prev and current, but the checksums vary then current replaces prev
   *
   * 4) if a file exists in current but not prev, then it is an addition
   */
  private def diff(prev: Path, current: Path) : Either[Seq[Throwable], (Seq[Addition], Seq[Update], Seq[Removal])] = {

    def removalsOrUpdates() : Either[Seq[Throwable], Seq[Either[Removal, Update]]] = {
      listFiles(prev).flatMap { prevFiles =>
        prevFiles.foldLeft[Either[Seq[Throwable], Vector[Either[Removal, Update]]]](Right(Vector.empty)) {
          case (acc, prevFile) =>
            acc.flatMap { collected =>
              removalOrUpdate(prevFile).map {
                case Some(value) => collected :+ value
                case None => collected
              }
            }
        }.map(_.toSeq)
      }
    }

    def removalOrUpdate(prevFile: Path): Either[Seq[Throwable], Option[Either[Removal, Update]]] = {
      val currentFile = current.resolve(prevFile.getFileName)
      if(Files.exists(currentFile)) {
        sameChecksum(checksum(prevFile), checksum(currentFile)).map { checksumsMatch =>
          if(checksumsMatch) {
            // no change
            None
          } else {
            // update
            Some(LocalIndexableRootObject(currentFile).asRight)
          }
        }
      } else {
        // removal
        val prevObjectId = readObjectId(prevFile, mapper)
        Right(prevObjectId.map(_.asLeft))
      }
    }

    def additions(): Either[Seq[Throwable], Seq[Addition]] = {
      listFiles(current)
        .map(_.filter(currentFile => !Files.exists(prev.resolve(currentFile.getFileName))))
        .map(_.map(LocalIndexableRootObject(_)))
    }

    def split[L, R](lrs: Seq[Either[L, R]]) : (Seq[L], Seq[R]) = {
      lrs.foldLeft((Seq.empty[L], Seq.empty[R])) { (leftsRights, lr) =>
        val (lefts, rights) = leftsRights
        lr match {
          case Left(l) => (lefts :+ l, rights)
          case Right(r) => (lefts, rights :+ r)
        }
      }
    }

    if(logger.isTraceEnabled) {
      logger.trace(s"Performing diff between: prev='$prev' and current='$current'")
    }

    removalsOrUpdates()
      .flatMap(rou => additions().map { adds =>
        val (rems, upds) = split(rou)
        (adds, upds, rems)
      })
  }

  private def listFiles(dir: Path) : Either[Seq[Throwable], Seq[Path]] = {
    if (!Files.isDirectory(dir)) {
      Right(Seq.empty)
    } else {
      Using(Files.list(dir)) { stream =>
        stream
          .filter(Files.isRegularFile(_))
          .collect(Collectors.toList())
          .asScala.toSeq
      }.toEither.leftMap(Seq(_))
    }
  }

  private def findPreviousDir(timestampDir: Path): Option[Path] = {
    val timestamp = timestampDir.getFileName.toString.toLong
    val docDir = timestampDir.getParent
    getLatestTimestampDir(docDir, Some(timestamp))
  }

  private def getDocDir(documentDirName: String) = indexDir.resolve(documentDirName)

  private def getTimestampDir(documentDirName: String, timestamp: Long) = getDocDir(documentDirName).resolve(timestamp.toString)

  /**
    * Gets a documnet id
    */
  private def filenameUsableDocumentId(userSpecifiedDocumentId: Option[String], documentId: Int): String = userSpecifiedDocumentId.map(base32Encode)getOrElse(documentId.toString)

  private def filenameUsableNodeId(userSpecifiedNodeId: Option[String], nodeId: Option[String]) = userSpecifiedNodeId.map(base32Encode).getOrElse(nodeId.getOrElse(DOCUMENT_NODE_ID))

  private def serializeJson(indexableRootObject: IndexableRootObject): String = {
    Using(new StringWriter()) { writer =>
        mapper.writeValue(writer, indexableRootObject)
        writer.toString
    }.get
  }

  private def checksum(file: Path): Either[Throwable, Array[Byte]] = Checksum.checksum(file, Checksum.MD5)

  private def base32Encode(plain: String): String = {
    val base32 = new Base32()
    base32.encodeAsString(plain.getBytes(java.nio.charset.StandardCharsets.UTF_8))
  }
}
