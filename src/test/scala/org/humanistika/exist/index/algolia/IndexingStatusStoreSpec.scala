// This file is part of exist-algolia-index. See LICENSE for the GNU GPL version 3 text.

package org.humanistika.exist.index.algolia

import java.nio.file.Files

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import org.exist.util.FileUtils
import org.humanistika.exist.index.algolia.backend.IndexingStatusStore
import org.specs2.mutable.Specification

import scala.collection.JavaConverters._

class IndexingStatusStoreSpec extends Specification {

  "IndexingStatusStore" should {
    "persist collection health across reloads" in {
      val dataDir = Files.createTempDirectory("algolia-index-status-store")
      val collectionOne = "/db/apps/raskovnik-data/data/GE.RKMD"
      val collectionTwo = "/db/apps/raskovnik-data/data/MV.RGP"

      try {
        val initialStore = IndexingStatusStore(dataDir)
        initialStore.markCurrent("ras", Some(collectionOne), IndexingStatusStore.BATCH_WRITE, Some(0))

        val reloadedStore = IndexingStatusStore(dataDir)
        reloadedStore.markDegraded("ras", Some(collectionTwo), IndexingStatusStore.BATCH_WRITE, new RuntimeException("boom"))

        val statusFile = dataDir.resolve("algolia-index").resolve("status.json")
        val root = new ObjectMapper().readTree(statusFile.toFile)
        root.get("healthContractVersion").asInt() mustEqual IndexingStatusStore.COLLECTION_HEALTH_VERSION
        val collectionHealth = root.get("collectionHealth").asInstanceOf[ArrayNode]
        collectionHealth.size() mustEqual 2
        collectionHealth.elements().asScala.find(_.get("collection").asText() == collectionOne).get.get("state").asText() mustEqual IndexingStatusStore.CURRENT
        collectionHealth.elements().asScala.find(_.get("collection").asText() == collectionTwo).get.get("state").asText() mustEqual IndexingStatusStore.DEGRADED
      } finally {
        FileUtils.deleteQuietly(dataDir)
      }
    }

    "persist mutation counts in records and collection health" in {
      val dataDir = Files.createTempDirectory("algolia-index-status-store")
      val collection = "/db/apps/raskovnik-data/data/VSK.SR"

      try {
        val store = IndexingStatusStore(dataDir)
        store.markCurrent(
          "ras",
          Some(collection),
          IndexingStatusStore.BATCH_WRITE,
          Some(4),
          Some(IndexingStatusStore.MutationCounts(additions = 1, updates = 2, deletions = 1, batchChunks = 2))
        )

        val statusFile = dataDir.resolve("algolia-index").resolve("status.json")
        val root = new ObjectMapper().readTree(statusFile.toFile)
        val record = root.get("records").asInstanceOf[ArrayNode].get(0)
        val health = root.get("collectionHealth").asInstanceOf[ArrayNode].get(0)

        record.get("additions").asInt() mustEqual 1
        record.get("updates").asInt() mustEqual 2
        record.get("deletions").asInt() mustEqual 1
        record.get("batchChunks").asInt() mustEqual 2
        record.get("emittedRootObjects").asInt() mustEqual 3
        record.get("totalChanges").asInt() mustEqual 4
        health.get("additions").asInt() mustEqual 1
        health.get("updates").asInt() mustEqual 2
        health.get("deletions").asInt() mustEqual 1
      } finally {
        FileUtils.deleteQuietly(dataDir)
      }
    }
  }
}
