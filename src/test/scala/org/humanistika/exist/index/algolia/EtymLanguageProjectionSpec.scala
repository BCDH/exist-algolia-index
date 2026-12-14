// This file is part of exist-algolia-index. See LICENSE for the GNU GPL version 3 text.

package org.humanistika.exist.index.algolia

import java.io.StringWriter

import com.fasterxml.jackson.databind.ObjectMapper
import org.specs2.mutable.Specification

import scala.util.Using

class EtymLanguageProjectionSpec extends Specification {
  "EtymLanguageProjection" should {
    "collect and normalize language-label and canonical-etymon evidence from every etymology scope" in {
      val entry = DOMHelper.dom(
        """<entryFree xmlns="http://www.tei-c.org/ns/1.0">
          |  <etym><lang value=" tr ">*</lang></etym>
          |  <sense><etym><cit type="etymon"><form xml:lang="DE"><orth>Wort</orth></form></cit></etym></sense>
          |  <etym><cit type="etymon"><form xml:lang="tr"><orth>söz</orth></form></cit><foreign xml:lang="fr">prose</foreign></etym>
          |  <etym><lang value="not a tag">ignored</lang></etym>
          |  <etym><cit type="etymon"><form xml:lang="en_US"><orth>invalid</orth></form></cit></etym>
          |</entryFree>""".stripMargin
      ).getDocumentElement

      EtymLanguageProjection.languages(entry) mustEqual Seq("de", "tr")
    }

    "exclude language annotations outside etymology and legacy form markup from the facet" in {
      val entry = DOMHelper.dom(
        """<entryFree xmlns="http://www.tei-c.org/ns/1.0">
          |  <form xml:lang="fr"><orth>forme</orth></form>
          |  <etym><foreign xml:lang="tr">prose</foreign><mentioned xml:lang="de">mentioned</mentioned></etym>
          |</entryFree>""".stripMargin
      ).getDocumentElement

      EtymLanguageProjection.languages(entry) must beEmpty
    }

    "serialize a compact e.langs object without a nodeId or source XML" in {
      val indexable = IndexableRootObject(
        "/db/a1", 1, 2, None, None, Some("1"), None,
        Seq(Right(IndexableObject("e", Seq.empty, Map("langs" -> Seq("de", "tr")))))
      )

      val json = Using(new StringWriter()) { writer =>
        new ObjectMapper().writeValue(writer, indexable)
        writer.toString
      }.get

      json mustEqual """{"objectID":"1/2/1","collection":"/db/a1","documentID":2,"e":{"langs":["de","tr"]}}"""
    }

    "omit e when no valid etymological language evidence exists" in {
      val indexable = IndexableRootObject("/db/a1", 1, 2, None, None, Some("1"), None, Seq.empty)
      val json = new ObjectMapper().writeValueAsString(indexable)

      json must not(contain("\"e\""))
    }
  }
}
