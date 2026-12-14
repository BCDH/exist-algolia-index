// This file is part of exist-algolia-index. See LICENSE for the GNU GPL version 3 text.

package org.humanistika.exist.index.algolia

import org.specs2.Specification
import AlgoliaStreamListener._
import org.exist.dom.QName
import org.exist.dom.persistent.{AbstractCharacterData, AttrImpl, ElementImpl, TextImpl}
import org.exist.indexing.AbstractStreamListener
import org.exist.storage.{NodePath, NodePath2}
import org.exist.storage.txn.Txn

class AlgoliaStreamListenerSpec  extends Specification { def is = s2"""
  This is a specification to check the AlgoliaStreamListener

    startsWith
      returns true when path starts with other path $e1
      returns true when path starts with other root path $e2
      returns true when paths are equal $e3
      returns false when path does not start with other path $e4

    chained indexing
      forwards attributes and text with the original element path $forwardPaths
  """

  private val ns = {
    val map = new java.util.HashMap[String, String]
    map.put("tei", "http://www.tei-c.org/ns/1.0")
    map
  }

  def e1 = {
    val rootObjectPath = new NodePath(ns,   "/tei:TEI/tei:text/tei:body/tei:div/tei:entryFree")
    val attributePath = new NodePath(ns,    "/tei:TEI/tei:text/tei:body/tei:div/tei:entryFree/tei:form/tei:orth/@norm")
    attributePath.startsWith(rootObjectPath) must beTrue
  }

  def e2 = {
    val rootObjectPath = new NodePath(ns,   "")
    val attributePath = new NodePath(ns,    "/tei:TEI/tei:text/tei:body/tei:div/tei:entryFree/tei:form/tei:orth/@norm")
    attributePath.startsWith(rootObjectPath) must beTrue
  }

  def e3 = {
    val rootObjectPath = new NodePath(ns,   "/tei:TEI/tei:text/tei:body/tei:div/tei:entryFree")
    val attributePath = new NodePath(ns,    "/tei:TEI/tei:text/tei:body/tei:div/tei:entryFree")
    attributePath.startsWith(rootObjectPath) must beTrue
  }

  def e4 = {
    val rootObjectPath = new NodePath(ns,   "/x/y/z")
    val attributePath = new NodePath(ns,    "/tei:TEI/tei:text/tei:body/tei:div/tei:entryFree/tei:form/tei:orth/@norm")
    attributePath.startsWith(rootObjectPath) must beFalse
  }

  def forwardPaths = {
    val worker = new AlgoliaIndexWorker(null, null, null, null)
    val listener = new AlgoliaStreamListener(worker, null, null)
    val element = new ElementImpl()
    element.setQName(new QName("entry"))
    val attribute = new AttrImpl()
    attribute.setQName(new QName("id"))
    val path = new NodePath2()
    path.addComponent(element.getQName)

    var attributePath: NodePath = null
    var textPath: NodePath = null
    listener.setNextInChain(new AbstractStreamListener {
      override def getWorker = worker
      override def attribute(transaction: Txn, attribute: AttrImpl, receivedPath: NodePath): Unit =
        attributePath = receivedPath
      override def characters(transaction: Txn, text: AbstractCharacterData, receivedPath: NodePath): Unit =
        textPath = receivedPath
    })

    listener.startElement(null, element, path)
    listener.attribute(null, attribute, path)
    listener.characters(null, new TextImpl("lemma"), path)

    (attributePath eq path, textPath eq path, path.length()) mustEqual ((true, true, 1))
  }

}
