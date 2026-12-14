// This file is part of exist-algolia-index. See LICENSE for the GNU GPL version 3 text.

package org.humanistika.exist.index.algolia

import org.exist.collections.Collection
import org.exist.collections.triggers.{DocumentTrigger, TriggerException}
import org.exist.dom.persistent.DocumentImpl
import org.exist.storage.DBBroker
import org.exist.storage.txn.Txn
import org.exist.xmldb.XmldbURI

import scala.util.control.NonFatal

/** Picks up persistent node updates even when no index worker asks to walk the document.
  * This is a document trigger only, not a SAX filter on the XML store path.
  */
final class AlgoliaUpdateTrigger extends DocumentTrigger {
  override def beforeUpdateDocument(broker: DBBroker, txn: Txn, doc: DocumentImpl): Unit = {
    broker.getBrokerPool.getIndexManager.getIndexById(AlgoliaIndex.ID) match {
      case index: AlgoliaIndex if index.hasCommittedJobs && doc.getResourceType == DocumentImpl.XML_FILE =>
        val configured = Option(doc.getCollection.getIndexConfiguration(broker))
          .exists(_.getCustomIndexSpec(AlgoliaIndex.ID) != null)
        if (configured) {
          try index.deferDocument(txn, doc.getURI.toString)
          catch {
            // The after-update hook swallows exceptions in eXist 6.4.1. Queue before
            // the mutation so a persistence failure cannot silently lose the refresh.
            case NonFatal(error) =>
              val failure = new TriggerException(s"Could not queue Algolia update for ${doc.getURI}")
              failure.initCause(error)
              throw failure
          }
        }
      case _ => ()
    }
  }

  override def configure(broker: DBBroker, txn: Txn, parent: Collection,
                         parameters: java.util.Map[String, java.util.List[_]]): Unit = ()
  override def beforeCreateDocument(broker: DBBroker, txn: Txn, uri: XmldbURI): Unit = ()
  override def afterCreateDocument(broker: DBBroker, txn: Txn, doc: DocumentImpl): Unit = ()
  override def afterUpdateDocument(broker: DBBroker, txn: Txn, doc: DocumentImpl): Unit = ()
  override def beforeUpdateDocumentMetadata(broker: DBBroker, txn: Txn, doc: DocumentImpl): Unit = ()
  override def afterUpdateDocumentMetadata(broker: DBBroker, txn: Txn, doc: DocumentImpl): Unit = ()
  override def beforeCopyDocument(broker: DBBroker, txn: Txn, doc: DocumentImpl, newUri: XmldbURI): Unit = ()
  override def afterCopyDocument(broker: DBBroker, txn: Txn, doc: DocumentImpl, oldUri: XmldbURI): Unit = ()
  override def beforeMoveDocument(broker: DBBroker, txn: Txn, doc: DocumentImpl, newUri: XmldbURI): Unit = ()
  override def afterMoveDocument(broker: DBBroker, txn: Txn, doc: DocumentImpl, oldUri: XmldbURI): Unit = ()
  override def beforeDeleteDocument(broker: DBBroker, txn: Txn, doc: DocumentImpl): Unit = ()
  override def afterDeleteDocument(broker: DBBroker, txn: Txn, uri: XmldbURI): Unit = ()
  private var validating = false
  override def isValidating: Boolean = validating
  override def setValidating(value: Boolean): Unit = validating = value
}
