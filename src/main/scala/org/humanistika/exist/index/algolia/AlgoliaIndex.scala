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

package org.humanistika.exist.index.algolia

import java.nio.file.Path

import org.apache.logging.log4j.{LogManager, Logger}
import org.exist.indexing.{AbstractIndex, IndexWorker}
import org.exist.storage.{BrokerPool, DBBroker}
import org.w3c.dom.Element
import AlgoliaIndex._
import akka.actor.{ActorRef, ActorSystem, Props}
import org.humanistika.exist.index.algolia.backend.{DocumentIndexJobs, IncrementalIndexingManagerActor}
import org.humanistika.exist.index.algolia.backend.IncrementalIndexingManagerActor.DropIndexes
import org.humanistika.exist.index.algolia.backend.IncrementalIndexingManagerActor.RemoveForDocument
import org.exist.storage.txn.Txn

import scala.collection.JavaConverters._
import scala.concurrent.Await

object AlgoliaIndex {
  private val LOG: Logger = LogManager.getLogger(classOf[AlgoliaIndex])
  val ID: String = AlgoliaIndex.getClass.getName
  val DEFAULT_SYSTEM_NAME = "AlgoliaIndex"
  val DEFAULT_BATCH_SIZE = 1000
  case class IndexingSettings(defaultBatchSize: Int = DEFAULT_BATCH_SIZE, perIndexBatchSize: Map[IndexName, Int] = Map.empty) {
    def batchSizeFor(indexName: IndexName): Int = perIndexBatchSize.getOrElse(indexName, defaultBatchSize)
  }
  case class Authentication(applicationId: String, adminApiKey: String, indexingSettings: IndexingSettings = IndexingSettings())

  private def positiveIntAttribute(config: Element, names: String*): Option[Int] =
    names
      .map(name => if (config.hasAttribute(name)) Option(config.getAttribute(name)).map(_.trim).filter(_.nonEmpty) else None)
      .collectFirst { case Some(value) => value }
      .flatMap { value =>
        scala.util.Try(value.toInt).toOption.filter(_ > 0).orElse {
          LOG.warn(s"Ignoring invalid Algolia batch size value: $value")
          None
        }
      }
}

/**
  * @param _system allows us to inject an ActorSystem for our tests
  * @param _incrementalIndexingManagerActor allows us to inject a TestKit ActorRef for our Tests
  */
class AlgoliaIndex(_system: Option[ActorSystem] = None, _incrementalIndexingManagerActor: Option[ActorRef] = None,
                   private[algolia] val testCommittedJobs: Boolean = false) extends AbstractIndex {
  private var system: Option[ActorSystem] = None
  private var incrementalIndexingManagerActor: Option[ActorRef] = None
  private var apiAuthentication: Option[Authentication] = None
  @volatile private var documentJobs: Option[DocumentIndexJobs] = None

  private[algolia] def hasCommittedJobs: Boolean = documentJobs.nonEmpty

  private[algolia] def deferDocument(transaction: Txn, uri: String, removed: Seq[RemoveForDocument] = Seq.empty): Boolean =
    documentJobs.exists { jobs =>
      jobs.submit(transaction, uri, removed)
      true
    }

  private[algolia] def startDocumentJobs(): Unit = {
    if (documentJobs.isEmpty && (_incrementalIndexingManagerActor.isEmpty || testCommittedJobs)) {
      this.documentJobs = for (actor <- incrementalIndexingManagerActor; auth <- apiAuthentication)
        yield new DocumentIndexJobs(this, getDataDir, auth.applicationId, actor)
      this.documentJobs.foreach(_.start())
    }
  }

  private[algolia] def stopDocumentJobs(): Unit = {
    this.documentJobs.foreach(_.close())
    this.documentJobs = None
  }

  /**
    * Default constructor needed for use with eXist-db
    */
  def this() {
    this(None, None, false)
  }

  override def configure(pool: BrokerPool, dataDir: Path, config: Element) {
    // get the authentication credentials from the config
    val applicationId = Option(config.getAttribute("application-id"))
    val adminApiKey = Option(config.getAttribute("admin-api-key"))
    if(applicationId.isEmpty) {
      LOG.error("You must specify an Application ID for use with Algolia")
    }
    if(adminApiKey.isEmpty) {
      LOG.error("You must specify an Admin API Key for use with Algolia")
    }

    val indexingSettings = IndexingSettings(
      defaultBatchSize = positiveIntAttribute(config, "batch-size", "batchSize").getOrElse(DEFAULT_BATCH_SIZE)
    )

    this.apiAuthentication = applicationId.flatMap(id => adminApiKey.map(key => Authentication(id, key, indexingSettings)))

    super.configure(pool, dataDir, config)
  }

  override def open() {
    this.system = _system.orElse(Some(ActorSystem(DEFAULT_SYSTEM_NAME)))
    this.incrementalIndexingManagerActor = _incrementalIndexingManagerActor.orElse(system.map(_.actorOf(Props(classOf[IncrementalIndexingManagerActor], getDataDir), IncrementalIndexingManagerActor.ACTOR_NAME)))
    this.incrementalIndexingManagerActor.foreach(actor => apiAuthentication.foreach(auth => actor ! auth))
    startDocumentJobs()
    // The trigger is stateless and resolves the currently registered index for each invocation.
    // eXist has no unregisterDocumentTrigger API, so retain one proxy for the lifetime of this pool.
    if (hasCommittedJobs && !getBrokerPool.getDocumentTriggers.asScala.exists(_.getClazz == classOf[AlgoliaUpdateTrigger]))
      getBrokerPool.registerDocumentTrigger(classOf[AlgoliaUpdateTrigger])

    // recommended by Algolia
    java.security.Security.setProperty("networkaddress.cache.ttl", "60")
  }

  override def close() {
    stopDocumentJobs()
    system match {
      case Some(sys) =>
        import scala.concurrent.duration._
        Await.ready(sys.terminate(), 2.minutes)
        system = None // remember we have stopped!

      case None =>
    }
  }

  override def getWorker(broker: DBBroker): IndexWorker = {
    system match {
      case Some(sys) =>
        incrementalIndexingManagerActor.map(new AlgoliaIndexWorker(this, broker, sys, _)).getOrElse(null)
      case _ =>
        null
    }
  }

  override def remove(): Unit = {
    incrementalIndexingManagerActor.foreach(_ ! DropIndexes)
  }

  override def checkIndex(broker: DBBroker) = false

  override def sync() {
    //TODO(AR) implement?
  }
}
