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

import jakarta.xml.bind.JAXBContext

import org.exist.collections.Collection
import org.exist.dom.persistent._
import org.exist.indexing.StreamListener.ReindexMode
import org.exist.indexing.{IndexController, IndexWorker, StreamListener}
import org.exist.storage.{DBBroker, NodePath}
import org.exist.util.Occurrences
import org.exist.xquery.XQueryContext
import org.exist_db.collection_config._1.Algolia
import org.w3c.dom.{Element, Node, NodeList}
import AlgoliaIndexWorker._
import akka.actor.{ActorRef, ActorSystem}
import org.apache.logging.log4j.{LogManager, Logger}
import org.humanistika.exist.index.algolia.backend.IncrementalIndexingManagerActor.{FlushPendingCollectionRemovals, RemoveForCollection}

import scala.collection.JavaConverters._

object AlgoliaIndexWorker {
  private val LOG: Logger = LogManager.getLogger(classOf[AlgoliaIndexWorker])

  private val CONFIG_ROOT_ELEMENT_NAME = "algolia"
  private val COLLECTION_CONFIG_NS = "http://exist-db.org/collection-config/1.0"

  case class Context(var document: Option[DocumentImpl], var mode: Option[ReindexMode])

  private def indexNames(config: Algolia): Seq[String] =
    config.getIndex.asScala.map(_.getName).toSeq
}


class AlgoliaIndexWorker(index: AlgoliaIndex, broker: DBBroker, system: ActorSystem, incrementalIndexingManagerActor: ActorRef) extends IndexWorker {
  private var indexConfig: Option[Algolia] = None
  private var pendingCollectionRemovalFlush = false
  private val currentContext = Context(None, None)
  private val listener = new AlgoliaStreamListener(this, broker, incrementalIndexingManagerActor)

  def getIndex = index

  override def configure(indexController: IndexController, configNodes: NodeList, namespaces: java.util.Map[String, String]): AnyRef = {
    def filterConfigElement(node: Node): Option[Element] = {
      if(node.getNodeType == Node.ELEMENT_NODE
          && node.getLocalName == CONFIG_ROOT_ELEMENT_NAME
          && node.getNamespaceURI == COLLECTION_CONFIG_NS) {
        Some(node.asInstanceOf[Element])
      } else {
        None
      }
    }

    def loadJaxbConfig(algoliaConfigElement: Element): Option[Algolia] = {
      val jaxb = JAXBContext.newInstance(classOf[Algolia].getPackage.getName)
      val unmarshaller = jaxb.createUnmarshaller()
      Some(unmarshaller.unmarshal(algoliaConfigElement).asInstanceOf[Algolia])
    }

    val algoliaConfigElements = for(idx <- (0 until configNodes.getLength))
      yield filterConfigElement(configNodes.item(idx))

    val algoliaConfigElement = algoliaConfigElements
      .foldLeft(Seq.empty[Element])((accum, x) => if(x.nonEmpty) accum :+ x.get else accum)
      .headOption

    this.indexConfig = algoliaConfigElement.flatMap(loadJaxbConfig(_))
    this.indexConfig.map(listener.configure)

    // return the index config which will be kept by eXist for later calls to {@link #setDocument(document)
    indexConfig.getOrElse(null)
  }

  override def getDocument = currentContext.document.getOrElse(null)

  override def setDocument(document: DocumentImpl) = setDocument(document, ReindexMode.UNKNOWN)

  override def setDocument(document: DocumentImpl, mode: ReindexMode) {
    currentContext.document = Option(document)
    currentContext.mode = Some(mode)

    // Collection reindexing also visits binary resources. Clear the previous
    // document's config so even a retained listener bypasses this resource.
    if (document.getResourceType != DocumentImpl.XML_FILE) {
      indexConfig = None
      return
    }

    this.indexConfig = Option(document.getCollection().getIndexConfiguration(broker))
          .flatMap(indexSpec => Option(indexSpec.getCustomIndexSpec(AlgoliaIndex.ID).asInstanceOf[Algolia]))
    this.indexConfig.map(listener.configure)

    val collectionPath = document.getCollection.getURI.getCollectionPath
    val documentId = document.getDocId
    this.indexConfig match {
      case Some(config) =>
        if (LOG.isInfoEnabled) {
          LOG.info(
            s"Resolved Algolia config for collectionPath=$collectionPath documentId=$documentId mode=$mode indexes=${indexNames(config).mkString(",")}"
          )
        }
      case None if mode == ReindexMode.STORE || mode == ReindexMode.REMOVE_ALL_NODES =>
        LOG.warn(
          s"No Algolia config resolved for collectionPath=$collectionPath documentId=$documentId mode=$mode; skipping Algolia listener for this document."
        )
      case None =>
        if (LOG.isDebugEnabled) {
          LOG.debug(
            s"No Algolia config resolved for collectionPath=$collectionPath documentId=$documentId mode=$mode"
          )
        }
    }
  }

  override def getMode = currentContext.mode.getOrElse(ReindexMode.UNKNOWN)

  override def setMode(mode: ReindexMode) {
    currentContext.mode = Some(mode)
  }

  override def flush() {
    if (pendingCollectionRemovalFlush) {
      incrementalIndexingManagerActor ! FlushPendingCollectionRemovals
      pendingCollectionRemovalFlush = false
    }
  }

  override def checkIndex(broker: DBBroker) = false

  override def scanIndex(context: XQueryContext, documentSet: DocumentSet, nodeSet: NodeSet, map: java.util.Map[_, _]): Array[Occurrences] = ???

  override def getQueryRewriter(context: XQueryContext) = null
  override def getMatchListener(broker: DBBroker, nodeProxy: NodeProxy) = null //TODO(AR) implement if we want to support Kwic etc

  override def removeCollection(collection: Collection, broker: DBBroker, reindex: Boolean) {
    if(reindex) {
      if(LOG.isTraceEnabled) {
        LOG.trace(s"Ignoring removeCollection for ${collection.getURI} as this is first part of a reindex operation, and will be taken care of by diff in the store stage!")
      }
    } else {
        val maybeCollectionAlgoliaConf: Option[Algolia] = Option(collection.getConfiguration(broker))
          .flatMap(collectionConfig => Option(collectionConfig.getIndexConfiguration)
            .flatMap(indexSpec => Option(indexSpec.getCustomIndexSpec(AlgoliaIndex.ID)).map(_.asInstanceOf[Algolia])))

        maybeCollectionAlgoliaConf match {
          case None =>
            if (LOG.isDebugEnabled) {
              LOG.debug("Skipping Algolia collection removal for {} because no Algolia collection config was found", collection.getURI)
            }

          case Some(collectionAlgoliaConf) =>
            val indexNames = collectionAlgoliaConf.getIndex.asScala.map(_.getName)
            for (indexName <- indexNames) {
              incrementalIndexingManagerActor ! RemoveForCollection(indexName, collection.getURI.getCollectionPath)
            }
            pendingCollectionRemovalFlush = indexNames.nonEmpty || pendingCollectionRemovalFlush
        }
      }
  }

  // Document triggers enqueue in-place updates without widening the native indexes' reindex scope.
  override def getReindexRoot[T <: IStoredNode[_ <: IStoredNode[_ <: AnyRef]]](node: IStoredNode[T], nodePath: NodePath, insert: Boolean, includeSelf: Boolean): IStoredNode[_ <: IStoredNode[_ <: AnyRef]] = null

  override def getIndexId: String = AlgoliaIndex.ID

  override def getIndexName = index.getIndexName

  /**
    * Only return the listener if we have a valid
    * configuration for the Collection
    */
  override def getListener: StreamListener =
    indexConfig match {
      case Some(_) =>
        listener
      case None =>
        if (LOG.isDebugEnabled) {
          val documentDetails = currentContext.document
            .map(document => s"collectionPath=${document.getCollection.getURI.getCollectionPath} documentId=${document.getDocId}")
            .getOrElse("documentId=<none>")
          LOG.debug(s"Returning no Algolia listener because no config is available ($documentDetails mode=${getMode})")
        }
        null
    }

  def getConfig = indexConfig
}
