// This file is part of exist-algolia-index. See LICENSE for the GNU GPL version 3 text.

package org.humanistika.exist.index.algolia

import java.nio.file.{Files, Path, Paths}
import akka.actor.{ActorRef, ActorSystem, Status}
import org.exist.collections.{Collection, CollectionConfiguration}
import org.exist.dom.persistent.DocumentImpl
import org.exist.indexing.IndexWorker
import org.exist.storage.txn.Txn
import org.exist.storage.{BrokerPool, DBBroker, ScalaBrokerPoolBridge}
import org.exist.util.{FileInputSource, MimeType, StringInputSource}
import org.exist.xmldb.XmldbURI
import org.exist.xquery.value.Sequence
import org.humanistika.exist.index.algolia.AlgoliaIndex.Authentication
import org.humanistika.exist.index.algolia.backend.IncrementalIndexingManagerActor.{Add, DeliverChanges, FinishDocument, StartDocument}
import org.specs2.mutable.Specification
import org.w3c.dom.Element
import AlgoliaStreamListenerIntegrationSpec._
import ExistAPIHelper._
import cats.syntax.either._

import scala.jdk.CollectionConverters._
import scala.util.Using
import scala.concurrent.duration._

object AlgoliaStreamListenerIntegrationSpec {
  def getTestResource(filename: String): Path = Paths.get(classOf[AlgoliaStreamListenerIntegrationSpec].getClassLoader.getResource(filename).toURI)
}

/**
  * Created by aretter on 07/05/2017.
  */
class AlgoliaStreamListenerIntegrationSpec extends Specification with ExistServerForEach {
  // Set sequential execution
  sequential

  override val configFile = Option(getTestResource("conf.xml"))


  "AlgoliaStreamListener when indexing a document" should {

    "skip binary XQuery scripts when reindexing mixed collections and draining old requests" in new AkkaTestkitSpecs2Support {
      implicit val brokerPool: BrokerPool = getBrokerPool
      val index = createAndRegisterAlgoliaIndex(system, Some(testActor), committedJobs = true)
      val parent = XmldbURI.create("/db/test-binary")
      val dictionaries = Seq(parent.append("ISJ.PERSJ"), parent.append("MBRT.RDG"))
      val script = XmldbURI.create("post-install.xq")
      def queued: Long = queuedRequests(index)

      expectMsgType[Authentication]
      storeCollectionConfig(index, parent, getTestResource("integration/basic/collection.xconf")) must beRight
      withBroker { broker =>
        injectAlgoliaIndexWorkerIfNotPresent(broker, index)
        withTxn { txn =>
          dictionaries.foreach { uri =>
            Using.resource(broker.getOrCreateCollection(txn, uri)) { collection =>
              broker.saveCollection(txn, collection)
              storeBinaryScript(broker, txn, collection, script)
            }
          }
          queued mustEqual 0L
        }
      }.flatMap(identity) must beRight

      storeTestDocument(index, dictionaries.head, getTestResource("integration/basic/VSK.TEST.xml"))
      expectMsgType[DeliverChanges](15.seconds).changes.additions.size mustEqual 5
      lastSender ! Status.Success(())
      awaitCond(queued == 0L, 10.seconds)

      withBroker { broker =>
        injectAlgoliaIndexWorkerIfNotPresent(broker, index)
        withTxn { txn =>
          broker.reindexCollection(txn, parent)
          // Uncommitted requests cannot drain yet. Only the XML document belongs here.
          queued mustEqual 1L
        }
      }.flatMap(identity) must beRight
      awaitCond(queued == 0L, 10.seconds)

      // Reproduce requests persisted by earlier plugin versions.
      withTxn { txn =>
        dictionaries.foreach(uri => index.deferDocument(txn, uri.append(script).toString) must beTrue)
        queued mustEqual 2L
      } must beRight
      awaitCond(queued == 0L, 10.seconds)
      expectNoMessage(250.millis)
    }

    "remove pending XML records instead of replaying them after binary replacement" in new AkkaTestkitSpecs2Support {
      implicit val brokerPool: BrokerPool = getBrokerPool
      val index = createAndRegisterAlgoliaIndex(system, Some(testActor), committedJobs = true)
      val uri = XmldbURI.create("/db/test-binary-replacement")
      storeCollectionConfig(index, uri, getTestResource("integration/basic/collection.xconf")) must beRight
      storeTestDocument(index, uri, getTestResource("integration/basic/VSK.TEST.xml"))
      expectMsgType[Authentication]
      val first = expectMsgType[DeliverChanges](15.seconds)
      first.changes.additions.size mustEqual 5

      // Replace the source while the first batch is still awaiting acknowledgement.
      withBroker { broker =>
        injectAlgoliaIndexWorkerIfNotPresent(broker, index)
        withTxn { txn =>
          Using.resource(broker.getCollection(uri)) { collection =>
            val name = XmldbURI.create("VSK.TEST.xml")
            collection.removeXMLResource(txn, broker, name)
            storeBinaryScript(broker, txn, collection, name)
          }
        }
      }.flatMap(identity) must beRight
      lastSender ! Status.Failure(new java.io.IOException("fixture offline"))
      val cleanup = expectMsgType[DeliverChanges](15.seconds)
      cleanup.changes.additions must beEmpty
      cleanup.changes.updates must beEmpty
      cleanup.changes.deletions.size mustEqual 5
      lastSender ! Status.Success(())
      awaitCond(queuedRequests(index) == 0L, 10.seconds)
    }

    "publish committed XML once and skip an identical write and reindex" in new AkkaTestkitSpecs2Support {
      implicit val brokerPool: BrokerPool = getBrokerPool
      val collection = XmldbURI.create("/db/test-fingerprint")
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor), committedJobs = true)
      val fixture = getTestResource("integration/basic/VSK.TEST.xml")
      storeCollectionConfig(algoliaIndex, collection, getTestResource("integration/basic/collection.xconf")) must beRight
      storeTestDocument(algoliaIndex, collection, fixture)
      expectMsgType[Authentication]
      val first = expectMsgType[DeliverChanges](15.seconds)
      first.changes.additions.size mustEqual 5
      lastSender ! Status.Success(())
      storeTestDocument(algoliaIndex, collection, fixture)
      withBroker { broker =>
        withTxn { txn =>
          injectAlgoliaIndexWorkerIfNotPresent(broker, algoliaIndex)
          broker.reindexCollection(txn, collection)
        }
      }
      expectNoMessage(5.seconds)

      val edited = Files.createTempFile("algolia-edited", ".xml")
      try {
        val xml = new String(Files.readAllBytes(fixture), java.nio.charset.StandardCharsets.UTF_8)
        Files.write(edited, xml.replaceFirst("(?s)<entryFree.*?</entryFree>", "").getBytes(java.nio.charset.StandardCharsets.UTF_8))
        withBroker { broker =>
          withTxn { txn =>
            injectAlgoliaIndexWorkerIfNotPresent(broker, algoliaIndex)
            Using.resource(broker.getCollection(collection)) { stored =>
              Using.resource(new FileInputSource(edited)) { source =>
                broker.storeDocument(txn, XmldbURI.create("aborted.xml"), source, MimeType.XML_TYPE, stored)
              }
              throw new IllegalStateException("fixture abort")
            }
          }
        }.flatMap(identity) must beLeft
        expectNoMessage(3.seconds)
        storeTestDocument(algoliaIndex, collection, edited)
        val update = expectMsgType[DeliverChanges](15.seconds)
        update.changes.deletions.size mustEqual 1
        lastSender ! Status.Failure(new java.io.IOException("fixture offline"))
        algoliaIndex.stopDocumentJobs()
        algoliaIndex.startDocumentJobs()
        val retry = expectMsgType[DeliverChanges](15.seconds)
        retry.changes mustEqual update.changes
        lastSender ! Status.Success(())
        withBroker { broker =>
          withTxn { txn =>
            injectAlgoliaIndexWorkerIfNotPresent(broker, algoliaIndex)
            Using.resource(broker.getCollection(collection)) { stored =>
              stored.removeXMLResource(txn, broker, XmldbURI.create("VSK.TEST.xml"))
            }
          }
        }.flatMap(identity) must beRight
        val deletion = expectMsgType[DeliverChanges](15.seconds)
        deletion.changes.deletions.size mustEqual 4
        lastSender ! Status.Success(())
      } finally Files.deleteIfExists(edited)
    }

    "queue one committed refresh for in-place node updates under inherited rules" in new AkkaTestkitSpecs2Support {
      implicit val brokerPool: BrokerPool = getBrokerPool
      val parent = XmldbURI.create("/db/test-node-updates")
      val collection = parent.append("VSK")
      val unconfigured = XmldbURI.create("/db/test-no-algolia")
      val index = createAndRegisterAlgoliaIndex(system, Some(testActor), committedJobs = true)
      val fixture = getTestResource("integration/basic/VSK.TEST.xml")
      storeCollectionConfig(index, parent, getTestResource("integration/basic/collection.xconf")) must beRight
      storeTestDocument(index, collection, fixture)
      expectMsgType[Authentication]
      val initial = expectMsgType[DeliverChanges](15.seconds)
      initial.changes.additions.size mustEqual 5
      lastSender ! Status.Success(())

      def queued: Long = queuedRequests(index)
      awaitCond(queued == 0L, 10.seconds)
      val doc = s"doc('${collection.append("VSK.TEST.xml")}')"
      def entry(id: String): String = s"id('VSK.SR.$id', $doc)"

      def execute(broker: DBBroker, query: String): Unit = {
        injectAlgoliaIndexWorkerIfNotPresent(broker, index)
        brokerPool.getXQueryService.execute(broker, query, Sequence.EMPTY_SEQUENCE)
        ()
      }

      // Each operation takes its own reusable handle to the same eXist transaction.
      // A replacement and an insertion also issue nested stream callbacks.
      withBroker { broker =>
        withTxn { _ =>
          execute(broker, s"""update replace ${entry("Adam")} with
            <entryFree xmlns="http://www.tei-c.org/ns/1.0" xml:id="VSK.SR.Adam">
              <form><orth>Replacement</orth></form>
            </entryFree>""")
          execute(broker, s"""update value ${entry("Addam")}/*:form/*:orth/text() with "Changed" """)
          execute(broker, s"""update insert
            <entryFree xmlns="http://www.tei-c.org/ns/1.0" xml:id="VSK.SR.Extra"><form><orth>Extra</orth></form></entryFree>
            into ($doc//*:div)[1]""")
          execute(broker, s"""update delete ${entry("Adamm")}""")
          queued mustEqual 1L
          expectNoMessage(2500.millis)
          queued mustEqual 1L
        }
      }.flatMap(identity) must beRight

      val changed = expectMsgType[DeliverChanges](15.seconds)
      changed.changes.additions.size mustEqual 1
      changed.changes.deletions.size mustEqual 1
      changed.changes.updates.size mustEqual 2
      lastSender ! Status.Success(())
      awaitCond(queued == 0L, 10.seconds)

      storeTestDocument(index, unconfigured, fixture)
      queued mustEqual 0L
      withBroker { broker =>
        withTxn { _ =>
          execute(broker, s"""update value (doc('${unconfigured.append("VSK.TEST.xml")}')//*:orth)[1] with "Ignored" """)
          queued mustEqual 0L
        }
      }.flatMap(identity) must beRight

      val abort = withBroker { broker =>
        withTxn { _ =>
          execute(broker, s"""update value ${entry("Addam")}/*:form/*:orth/text() with "Aborted" """)
          queued mustEqual 1L
          throw new IllegalStateException("fixture abort")
        }
      }.flatMap(identity)
      abort.left.map(_.getMessage) must beLeft("fixture abort")
      queued mustEqual 0L
      expectNoMessage(2500.millis)
    }

    "produce the correct actor messages for a basic index config" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-basic"
      val testCollectionPath = XmldbURI.create("/db/test-integration-basic")

      // register our index
      implicit val brokerPool : BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      // set up an index configuration
      val collectionConfigPath = storeCollectionConfig(algoliaIndex, testCollectionPath, getTestResource("integration/basic/collection.xconf"))
      collectionConfigPath must beRight

      // store some data (which will be indexed)
      val (collectionId, docId) = storeTestDocument(algoliaIndex, testCollectionPath, getTestResource("integration/basic/VSK.TEST.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = testCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.4"), None, Seq(
        Left(("dict", Seq("1.5.2.2.4.1"))),
        Left(("lemma", Seq("1.5.2.2.4.3.3"))),
        Left(("tr", Seq("1.5.2.2.4.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.6"), None, Seq(
        Left(("dict", Seq("1.5.2.2.6.1"))),
        Left(("lemma", Seq("1.5.2.2.6.3.3"))),
        Left(("tr", Seq("1.5.2.2.6.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.8"), None, Seq(
        Left(("dict", Seq("1.5.2.2.8.1"))),
        Left(("lemma", Seq("1.5.2.2.8.3.3"))),
        Left(("tr", Seq("1.5.2.2.8.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.10"), None, Seq(
        Left(("dict", Seq("1.5.2.2.10.1"))),
        Left(("lemma", Seq("1.5.2.2.10.3.3"))),
        Left(("tr", Seq("1.5.2.2.10.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.12"), None, Seq(
        Left(("dict", Seq("1.5.2.2.12.1"))),
        Left(("lemma", Seq("1.5.2.2.12.3.3"))),
        Left(("tr", Seq("1.5.2.2.12.9.3.3")))))
      expectMsg(FinishDocument(indexName, None, collectionId, docId))
    }

    "produce the correct actor messages when config is inherited from a parent collection" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-basic"
      val parentCollectionPath = XmldbURI.create("/db/test-integration-parent-config")
      val childCollectionPath = parentCollectionPath.append("GE.RKMD")

      implicit val brokerPool: BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      val collectionConfigPath = storeCollectionConfig(algoliaIndex, parentCollectionPath, getTestResource("integration/basic/collection.xconf"))
      collectionConfigPath must beRight

      val (collectionId, docId) = storeTestDocument(algoliaIndex, childCollectionPath, getTestResource("integration/basic/VSK.TEST.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = childCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.4"), None, Seq(
        Left(("dict", Seq("1.5.2.2.4.1"))),
        Left(("lemma", Seq("1.5.2.2.4.3.3"))),
        Left(("tr", Seq("1.5.2.2.4.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.6"), None, Seq(
        Left(("dict", Seq("1.5.2.2.6.1"))),
        Left(("lemma", Seq("1.5.2.2.6.3.3"))),
        Left(("tr", Seq("1.5.2.2.6.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.8"), None, Seq(
        Left(("dict", Seq("1.5.2.2.8.1"))),
        Left(("lemma", Seq("1.5.2.2.8.3.3"))),
        Left(("tr", Seq("1.5.2.2.8.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.10"), None, Seq(
        Left(("dict", Seq("1.5.2.2.10.1"))),
        Left(("lemma", Seq("1.5.2.2.10.3.3"))),
        Left(("tr", Seq("1.5.2.2.10.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.12"), None, Seq(
        Left(("dict", Seq("1.5.2.2.12.1"))),
        Left(("lemma", Seq("1.5.2.2.12.3.3"))),
        Left(("tr", Seq("1.5.2.2.12.9.3.3")))))
      expectMsg(FinishDocument(indexName, None, collectionId, docId))
    }


    "produce the correct actor messages for elements with attributes" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-element-without-attributes"
      val testCollectionPath = XmldbURI.create("/db/test-integration-element-without-attributes")

      // register our index
      implicit val brokerPool : BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      // set up an index configuration
      val collectionConfigPath = storeCollectionConfig(algoliaIndex, testCollectionPath, getTestResource("integration/element-without-attributes/collection.xconf"))
      collectionConfigPath must beRight

      // store some data (which will be indexed)
      val (collectionId, docId) = storeTestDocument(algoliaIndex, testCollectionPath, getTestResource("integration/element-without-attributes/algolia-test.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = testCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.4"), None, Seq(
        Left(("lemma", Seq(
          "1.5.2.2.4.6.3",
          "1.5.2.2.4.8.5",
          "1.5.2.2.4.12.5")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.6"), None, Seq(
        Left(("lemma", Seq(
          "1.5.2.2.6.6.3")))))
      expectMsg(FinishDocument(indexName, None, collectionId, docId))
    }


    "produce the correct actor messages for a index config with predicates" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-predicate"
      val testCollectionPath = XmldbURI.create("/db/test-integration-predicate")

      // register our index
      implicit val brokerPool : BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      // set up an index configuration
      val collectionConfigPath = storeCollectionConfig(algoliaIndex, testCollectionPath, getTestResource("integration/predicate/collection.xconf"))
      collectionConfigPath must beRight

      // store some data (which will be indexed)
      val (collectionId, docId) = storeTestDocument(algoliaIndex, testCollectionPath, getTestResource("integration/predicate/VSK.TEST.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = testCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.4"), None, Seq(
        Left(("dict", Seq("1.5.2.2.4.1"))),
        Left(("lemma", Seq("1.5.2.2.4.3.3"))),
        Left(("tr", Seq("1.5.2.2.4.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.6"), None, Seq(
        Left(("dict", Seq("1.5.2.2.6.1"))),
        Left(("lemma", Seq("1.5.2.2.6.3.3"))),
        Left(("tr", Seq("1.5.2.2.6.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.8"), None, Seq(
        Left(("dict", Seq("1.5.2.2.8.1"))),
        Left(("lemma", Seq("1.5.2.2.8.3.3"))),
        Left(("tr", Seq("1.5.2.2.8.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.10"), None, Seq(
        Left(("dict", Seq("1.5.2.2.10.1"))),
        Left(("inverse-lemma", Seq("1.5.2.2.10.3.3"))),
        Left(("tr", Seq("1.5.2.2.10.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.12"), None, Seq(
        Left(("dict", Seq("1.5.2.2.12.1"))),
        Left(("lemma", Seq("1.5.2.2.12.3.3")))))
      expectMsg(FinishDocument(indexName, None, collectionId, docId))
    }

    "produce the correct actor messages for a index config with multiple predicates on a path" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-multi-predicates"
      val testCollectionPath = XmldbURI.create("/db/test-integration-multi-predicates")

      // register our index
      implicit val brokerPool : BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      // set up an index configuration
      val collectionConfigPath = storeCollectionConfig(algoliaIndex, testCollectionPath, getTestResource("integration/multi-predicates/collection.xconf"))
      collectionConfigPath must beRight

      // store some data (which will be indexed)
      val (collectionId, docId) = storeTestDocument(algoliaIndex, testCollectionPath, getTestResource("integration/multi-predicates/algolia-test.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = testCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.4"), None, Seq(
        Left(("trde", Seq("1.5.2.2.4.14.6.3", "1.5.2.2.4.16.6.3", "1.5.2.2.4.18.6.3", "1.5.2.2.4.18.8.3", "1.5.2.2.4.22.6.3", "1.5.2.2.4.24.8.3", "1.5.2.2.4.26.6.3"))),
        Left(("trla", Seq("1.5.2.2.4.14.8.3", "1.5.2.2.4.14.10.5", "1.5.2.2.4.16.8.3", "1.5.2.2.4.18.10.3", "1.5.2.2.4.18.12.3", "1.5.2.2.4.22.8.3", "1.5.2.2.4.24.10.3", "1.5.2.2.4.26.8.3")))))
      expectMsg(FinishDocument(indexName, None, collectionId, docId))
    }


    "produce the correct actor messages for a basic index config with user specified docId" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-user-specified-docId"
      val userSpecifiedDocId = "VSK.TEST"
      val testCollectionPath = XmldbURI.create("/db/test-integration-user-specified-docId")

      // register our index
      implicit val brokerPool : BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      // set up an index configuration
      val collectionConfigPath = storeCollectionConfig(algoliaIndex, testCollectionPath, getTestResource("integration/user-specified-docId/collection.xconf"))
      collectionConfigPath must beRight

      // store some data (which will be indexed)
      val (collectionId, docId) = storeTestDocument(algoliaIndex, testCollectionPath, getTestResource("integration/user-specified-docId/VSK.TEST.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = testCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("1.5.2.2.4"), None, Seq(
        Left(("dict", Seq("1.5.2.2.4.1"))),
        Left(("lemma", Seq("1.5.2.2.4.3.3"))),
        Left(("tr", Seq("1.5.2.2.4.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("1.5.2.2.6"), None, Seq(
        Left(("dict", Seq("1.5.2.2.6.1"))),
        Left(("lemma", Seq("1.5.2.2.6.3.3"))),
        Left(("tr", Seq("1.5.2.2.6.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("1.5.2.2.8"), None, Seq(
        Left(("dict", Seq("1.5.2.2.8.1"))),
        Left(("lemma", Seq("1.5.2.2.8.3.3"))),
        Left(("tr", Seq("1.5.2.2.8.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("1.5.2.2.10"), None, Seq(
        Left(("dict", Seq("1.5.2.2.10.1"))),
        Left(("lemma", Seq("1.5.2.2.10.3.3"))),
        Left(("tr", Seq("1.5.2.2.10.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("1.5.2.2.12"), None, Seq(
        Left(("dict", Seq("1.5.2.2.12.1"))),
        Left(("lemma", Seq("1.5.2.2.12.3.3"))),
        Left(("tr", Seq("1.5.2.2.12.9.3.3")))))
      expectMsg(FinishDocument(indexName, Some(userSpecifiedDocId), collectionId, docId))
    }

    "produce the correct actor messages for a basic index config with user visibleBy" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-user-visibleBy"
      val userSpecifiedvisibleBy = "visibility"
      val testCollectionPath = XmldbURI.create("/db/test-integration-user-visibleBy")

      // register our index
      implicit val brokerPool: BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      // set up an index configuration
      storeCollectionConfig(algoliaIndex, testCollectionPath, getTestResource("integration/user-specified-visibleBy/collection.xconf"))

      // store some data (which will be indexed)
      val (collectionId, docId) = storeTestDocument(algoliaIndex, testCollectionPath, getTestResource("integration/user-specified-visibleBy/VSK.TEST.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = testCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, Some(userSpecifiedvisibleBy), Some("1.4.2.2.4"), None, Seq(
        Left(("dict", Seq("1.4.2.2.4.1"))),
        Left(("lemma", Seq("1.4.2.2.4.3.3"))),
        Left(("tr", Seq("1.4.2.2.4.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, Some(userSpecifiedvisibleBy), Some("1.4.2.2.6"), None, Seq(
        Left(("dict", Seq("1.4.2.2.6.1"))),
        Left(("lemma", Seq("1.4.2.2.6.3.3"))),
        Left(("tr", Seq("1.4.2.2.6.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, Some(userSpecifiedvisibleBy), Some("1.4.2.2.8"), None, Seq(
        Left(("dict", Seq("1.4.2.2.8.1"))),
        Left(("lemma", Seq("1.4.2.2.8.3.3"))),
        Left(("tr", Seq("1.4.2.2.8.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, Some(userSpecifiedvisibleBy), Some("1.4.2.2.10"), None, Seq(
        Left(("dict", Seq("1.4.2.2.10.1"))),
        Left(("lemma", Seq("1.4.2.2.10.3.3"))),
        Left(("tr", Seq("1.4.2.2.10.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, Some(userSpecifiedvisibleBy), Some("1.4.2.2.12"), None, Seq(
        Left(("dict", Seq("1.4.2.2.12.1"))),
        Left(("lemma", Seq("1.4.2.2.12.3.3"))),
        Left(("tr", Seq("1.4.2.2.12.9.3.3")))))
      expectMsg(FinishDocument(indexName, None, collectionId, docId))
    }


    "produce the correct actor messages for a basic index config with user specified docId and nodeId" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-user-specified-docId-and-nodeId"
      val userSpecifiedDocId = "VSK.TEST"
      val testCollectionPath = XmldbURI.create("/db/test-integration-user-specified-docId-and-nodeId")

      // register our index
      implicit val brokerPool : BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      // set up an index configuration
      val collectionConfigPath = storeCollectionConfig(algoliaIndex, testCollectionPath, getTestResource("integration/user-specified-docId-and-nodeId/collection.xconf"))
      collectionConfigPath must beRight

      // store some data (which will be indexed)
      val (collectionId, docId) = storeTestDocument(algoliaIndex, testCollectionPath, getTestResource("integration/user-specified-docId-and-nodeId/VSK.TEST.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = testCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("1.5.2.2.4"), Some("VSK.SR.Adam"), Seq(
        Left(("dict", Seq("1.5.2.2.4.1"))),
        Left(("lemma", Seq("1.5.2.2.4.3.3"))),
        Left(("tr", Seq("1.5.2.2.4.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("1.5.2.2.6"), Some("VSK.SR.Addam"), Seq(
        Left(("dict", Seq("1.5.2.2.6.1"))),
        Left(("lemma", Seq("1.5.2.2.6.3.3"))),
        Left(("tr", Seq("1.5.2.2.6.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("1.5.2.2.8"), Some("VSK.SR.Adamm"), Seq(
        Left(("dict", Seq("1.5.2.2.8.1"))),
        Left(("lemma", Seq("1.5.2.2.8.3.3"))),
        Left(("tr", Seq("1.5.2.2.8.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("1.5.2.2.10"), Some("VSK.SR.Adammm"), Seq(
        Left(("dict", Seq("1.5.2.2.10.1"))),
        Left(("lemma", Seq("1.5.2.2.10.3.3"))),
        Left(("tr", Seq("1.5.2.2.10.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("1.5.2.2.12"), Some("VSK.SR.Adammmm"), Seq(
        Left(("dict", Seq("1.5.2.2.12.1"))),
        Left(("lemma", Seq("1.5.2.2.12.3.3"))),
        Left(("tr", Seq("1.5.2.2.12.9.3.3")))))
      expectMsg(FinishDocument(indexName, Some(userSpecifiedDocId), collectionId, docId))
    }

    "keep fallback node ids when a configured user specified nodeId path is missing" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-missing-user-specified-nodeId"
      val testCollectionPath = XmldbURI.create("/db/test-integration-missing-user-specified-nodeId")

      implicit val brokerPool : BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      val collectionConfigPath = storeCollectionConfig(algoliaIndex, testCollectionPath, getTestResource("integration/missing-user-specified-nodeId/collection.xconf"))
      collectionConfigPath must beRight

      val (collectionId, docId) = storeTestDocument(algoliaIndex, testCollectionPath, getTestResource("integration/basic/VSK.TEST.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = testCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.4"), None, Seq(
        Left(("dict", Seq("1.5.2.2.4.1"))),
        Left(("lemma", Seq("1.5.2.2.4.3.3"))),
        Left(("tr", Seq("1.5.2.2.4.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.6"), None, Seq(
        Left(("dict", Seq("1.5.2.2.6.1"))),
        Left(("lemma", Seq("1.5.2.2.6.3.3"))),
        Left(("tr", Seq("1.5.2.2.6.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.8"), None, Seq(
        Left(("dict", Seq("1.5.2.2.8.1"))),
        Left(("lemma", Seq("1.5.2.2.8.3.3"))),
        Left(("tr", Seq("1.5.2.2.8.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.10"), None, Seq(
        Left(("dict", Seq("1.5.2.2.10.1"))),
        Left(("lemma", Seq("1.5.2.2.10.3.3"))),
        Left(("tr", Seq("1.5.2.2.10.9.3.3")))))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, None, None, Some("1.5.2.2.12"), None, Seq(
        Left(("dict", Seq("1.5.2.2.12.1"))),
        Left(("lemma", Seq("1.5.2.2.12.3.3"))),
        Left(("tr", Seq("1.5.2.2.12.9.3.3")))))
      expectMsg(FinishDocument(indexName, None, collectionId, docId))
    }

    "produce the correct actor messages for a object based index config with just text nodes in data" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-object-based-text-nodes"
      val userSpecifiedDocId = "MZ.RGJS"
      val testCollectionPath = XmldbURI.create("/db/test-integration-object-based-text-nodes")

      // register our index
      implicit val brokerPool : BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      // set up an index configuration
      val collectionConfigPath = storeCollectionConfig(algoliaIndex, testCollectionPath, getTestResource("integration/object-based-text-nodes/collection.xconf"))
      collectionConfigPath must beRight

      // store some data (which will be indexed)
      val (collectionId, docId) = storeTestDocument(algoliaIndex, testCollectionPath, getTestResource("integration/object-based-text-nodes/MZ.RGJS.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = testCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("4.6.2.2.4"), Some("MZ.RGJS.наводаџија"), Seq(
        Right(("e-e", Seq("4.6.2.2.4.7")))))
      expectMsg(FinishDocument(indexName, Some(userSpecifiedDocId), collectionId, docId))
    }

    "produce the correct actor messages for a object based index config with just attributes in data" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-object-based-attributes"
      val userSpecifiedDocId = "MZ.RGJS"
      val testCollectionPath = XmldbURI.create("/db/test-integration-object-based-attributes")

      // register our index
      implicit val brokerPool : BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      // set up an index configuration
      val collectionConfigPath = storeCollectionConfig(algoliaIndex, testCollectionPath, getTestResource("integration/object-based-attributes/collection.xconf"))
      collectionConfigPath must beRight

      // store some data (which will be indexed)
      val (collectionId, docId) = storeTestDocument(algoliaIndex, testCollectionPath, getTestResource("integration/object-based-attributes/MZ.RGJS.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = testCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("4.6.2.2.4"), Some("MZ.RGJS.наводаџија"), Seq(
        Right(("e-e", Seq("4.6.2.2.4.7")))))
      expectMsg(FinishDocument(indexName, Some(userSpecifiedDocId), collectionId, docId))
    }

    "produce the correct actor messages for a object based index config with just text nodes and attributes in data" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-object-based-text-nodes-and-attributes"
      val userSpecifiedDocId = "MZ.RGJS"
      val testCollectionPath = XmldbURI.create("/db/test-integration-object-based-text-nodes-and-attributes")

      // register our index
      implicit val brokerPool : BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      // set up an index configuration
      val collectionConfigPath = storeCollectionConfig(algoliaIndex, testCollectionPath, getTestResource("integration/object-based-text-nodes-and-attributes/collection.xconf"))
      collectionConfigPath must beRight

      // store some data (which will be indexed)
      val (collectionId, docId) = storeTestDocument(algoliaIndex, testCollectionPath, getTestResource("integration/object-based-text-nodes-and-attributes/MZ.RGJS.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = testCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("4.6.2.2.4"), Some("MZ.RGJS.наводаџија"), Seq(
        Right(("e-e", Seq("4.6.2.2.4.7")))))
      expectMsg(FinishDocument(indexName, Some(userSpecifiedDocId), collectionId, docId))
    }

    "produce the correct actor messages for a object based index config with just mixed content nodes in data" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-object-based-mixed-content-nodes"
      val userSpecifiedDocId = "mixed-content-etyms"
      val testCollectionPath = XmldbURI.create("/db/test-integration-object-based-mixed-content-nodes")

      // register our index
      implicit val brokerPool : BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      // set up an index configuration
      val collectionConfigPath = storeCollectionConfig(algoliaIndex, testCollectionPath, getTestResource("integration/object-based-mixed-content-nodes/collection.xconf"))
      collectionConfigPath must beRight

      // store some data (which will be indexed)
      val (collectionId, docId) = storeTestDocument(algoliaIndex, testCollectionPath, getTestResource("integration/object-based-mixed-content-nodes/mixed-content-etyms.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = testCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      val add = expectMsgType[Add]
      assertAdd(add)(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("3.5.2.2.4"), Some("VSK.SR.баба2"), Seq(
        Right(("e", Seq.empty))))
      add.indexableRootObject.children.collect {
        case Right(indexableObject) if indexableObject.name == "e" => indexableObject.compactFields
      } mustEqual Seq(Map("langs" -> Seq("de", "en", "tr")))
      expectMsg(FinishDocument(indexName, Some(userSpecifiedDocId), collectionId, docId))
    }

    "produce the correct actor messages for a attribute based index config with just text nodes in data" in new AkkaTestkitSpecs2Support {

      val indexName = "raskovnik-test-integration-attribute-based-text-nodes"
      val userSpecifiedDocId = "VSK.SR"
      val testCollectionPath = XmldbURI.create("/db/test-integration-attribute-based-text-nodes")

      // register our index
      implicit val brokerPool : BrokerPool = getBrokerPool
      val algoliaIndex = createAndRegisterAlgoliaIndex(system, Some(testActor))

      // set up an index configuration
      val collectionConfigPath = storeCollectionConfig(algoliaIndex, testCollectionPath, getTestResource("integration/attribute-based-text-nodes/collection.xconf"))
      collectionConfigPath must beRight

      // store some data (which will be indexed)
      val (collectionId, docId) = storeTestDocument(algoliaIndex, testCollectionPath, getTestResource("integration/attribute-based-text-nodes/VSK.SR.xml"))

      collectionId mustNotEqual -1
      docId mustNotEqual -1

      val collectionPath = testCollectionPath.getRawCollectionPath

      expectMsg(Authentication("some-application-id", "some-admin-api-key"))
      expectMsg(StartDocument(indexName, collectionId, docId))
      assertAdd(expectMsgType[Add])(indexName, collectionPath, collectionId, docId, Some(userSpecifiedDocId), None, Some("4.6.2.2.4"), Some("VSK.SR.џукела"), Seq(
        Left(("l", Seq("4.6.2.2.4.4.3"))),
        Left(("t-de", Seq("4.6.2.2.4.8.3.3"))),
        Left(("t-la", Seq("4.6.2.2.4.8.5.3")))))
      expectMsg(FinishDocument(indexName, Some(userSpecifiedDocId), collectionId, docId))
    }

  }


  type NameAndValueIds = (String, Seq[String])
  type IndexableAttributeNameAndValueIds = NameAndValueIds
  type IndexableObjectNameAndValueIds = NameAndValueIds

  private def assertAdd(addMsg: Add)(indexName: IndexName, collectionPath: CollectionPath, collectionId: CollectionId, documentId: DocumentId, userSpecifiedDocumentId: Option[UserSpecifiedDocumentId], userSpecifiedVisibleBy: Option[UserSpecifiedVisibleBy] , nodeId: Option[String], userSpecifiedNodeId: Option[UserSpecifiedNodeId], children: Seq[Either[IndexableAttributeNameAndValueIds, IndexableObjectNameAndValueIds]]) = {
    addMsg.indexName mustEqual indexName
    addMsg.indexableRootObject.collectionPath mustEqual collectionPath
    addMsg.indexableRootObject.collectionId mustEqual collectionId
    addMsg.indexableRootObject.documentId mustEqual documentId
    addMsg.indexableRootObject.userSpecifiedDocumentId mustEqual userSpecifiedDocumentId
    addMsg.indexableRootObject.userSpecifiedVisibleBy mustEqual userSpecifiedVisibleBy
    addMsg.indexableRootObject.nodeId mustEqual nodeId
    addMsg.indexableRootObject.userSpecifiedNodeId mustEqual userSpecifiedNodeId

    val actualChildren: Seq[Either[IndexableAttributeNameAndValueIds, IndexableObjectNameAndValueIds]] = addMsg.indexableRootObject.children.map(_.map(indexableObject => (indexableObject.name, indexableObject.values.map(_.id))).leftMap(indexableAttribute => (indexableAttribute.name, indexableAttribute.values.map(_.id))))
    actualChildren mustEqual children
  }

  private def createAndRegisterAlgoliaIndex(system: ActorSystem, incrementalIndexingManagerActor: Option[ActorRef],
                                           committedJobs: Boolean = false)(implicit brokerPool: BrokerPool): AlgoliaIndex = {
    val dataDir = brokerPool.getConfiguration.getProperty(ScalaBrokerPoolBridge.PROPERTY_DATA_DIR).asInstanceOf[Path]
    val indexModuleConfigElem = mockIndexModuleConfig()
    val algoliaIndex = new AlgoliaIndex(Some(system), incrementalIndexingManagerActor, committedJobs)
    algoliaIndex.configure(brokerPool, dataDir, indexModuleConfigElem)
    brokerPool.getIndexManager.registerIndex(algoliaIndex)
    algoliaIndex
  }

  private def storeCollectionConfig(algoliaIndex: AlgoliaIndex, testCollectionPath: XmldbURI, collectionXconfFile: Path)(implicit brokerPool: BrokerPool) : Either[Exception, XmldbURI] = {
    Using(new FileInputSource(collectionXconfFile)) { collectionConf =>
      withBroker { broker =>
        withTxn { txn =>
          injectAlgoliaIndexWorkerIfNotPresent(broker, algoliaIndex)

          Using(broker.getOrCreateCollection(txn, XmldbURI.CONFIG_COLLECTION_URI.append(testCollectionPath))) { collection =>
            broker.saveCollection(txn, collection)
            broker.storeDocument(txn, CollectionConfiguration.DEFAULT_COLLECTION_CONFIG_FILE_URI, collectionConf, MimeType.XML_TYPE, collection)

            XmldbURI.CONFIG_COLLECTION_URI.append(testCollectionPath).append(CollectionConfiguration.DEFAULT_COLLECTION_CONFIG_FILE_URI)
          }.get
        }
      }
    }.get.flatten
  }

  private def storeBinaryScript(broker: DBBroker, txn: Txn, collection: Collection, name: XmldbURI): Unit = {
    Using.resource(new StringInputSource("()".getBytes(java.nio.charset.StandardCharsets.UTF_8))) { source =>
      broker.storeDocument(txn, name, source, MimeType.XQUERY_TYPE, collection)
    }
    collection.getDocument(broker, name).getResourceType mustEqual DocumentImpl.BINARY_FILE
  }

  private def queuedRequests(index: AlgoliaIndex): Long = {
    val requests = index.getDataDir.resolve("algolia-index").resolve("requests")
    // List names only. The worker may acknowledge a file while we count it.
    Using.resource(Files.list(requests)) { apps =>
      apps.iterator().asScala.filter(Files.isDirectory(_)).map { app =>
        Using.resource(Files.list(app))(_.filter(_.getFileName.toString.endsWith(".json")).count())
      }.sum
    }
  }

  private def storeTestDocument(algoliaIndex: AlgoliaIndex, testCollectionPath: XmldbURI, documentFile: Path)(implicit brokerPool: BrokerPool): (Int, Int) = {
    Using(new FileInputSource(documentFile)) { dataFile =>
      withBroker { broker =>
        withTxn { txn =>

          injectAlgoliaIndexWorkerIfNotPresent(broker, algoliaIndex)

          Using(broker.getOrCreateCollection(txn, testCollectionPath)) { collection =>
            broker.saveCollection(txn, collection)
            val collectionId = collection.getId

            broker.storeDocument(txn, XmldbURI.create("VSK.TEST.xml"), dataFile, MimeType.XML_TYPE, collection)
            val doc = collection.getDocument(broker, XmldbURI.create("VSK.TEST.xml"))
            val docId = doc.getDocId

            (collectionId, docId)
          }.get
        }
      }.flatMap(identity) match {
        case Left(e) =>
          throw e
        case Right(result) =>
          result
      }
    }.get
  }

  private def mockIndexModuleConfig() : Element = {
    import org.easymock.EasyMock._
    val element: Element = mock(classOf[Element])

    expect(element.getAttribute("application-id")).andReturn("some-application-id")
    expect(element.getAttribute("admin-api-key")).andReturn("some-admin-api-key")
    expect(element.hasAttribute("batch-size")).andReturn(false)
    expect(element.hasAttribute("batchSize")).andReturn(false)
    expect(element.hasAttribute("id")).andReturn(true)
    expect(element.getAttribute("id")).andReturn("algolia-index")

    replay(element)

    element
  }

  private def injectAlgoliaIndexWorkerIfNotPresent(broker: DBBroker, algoliaIndex: AlgoliaIndex) = {
    val field = broker.getIndexController.getClass.getDeclaredField("indexWorkers")
    field.setAccessible(true)
    val indexWorkers = field.get(broker.getIndexController).asInstanceOf[java.util.Map[String, IndexWorker]]

    if (!indexWorkers.containsKey(AlgoliaIndex.ID)) {
      val algoliaIndexWorker = algoliaIndex.getWorker(broker)
      indexWorkers.put(AlgoliaIndex.ID, algoliaIndexWorker)
    }
  }
}
