// This file is part of exist-algolia-index. See LICENSE for the GNU GPL version 3 text.

/*
 * Copyright (C) 2026 Belgrade Center for Digital Humanities
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package org.humanistika.exist.index.algolia

import java.util.Locale

import org.w3c.dom.{Element, Node}

import scala.collection.mutable.ArrayBuffer

/**
  * Compact extraction used by the `etym-languages` object projection.
  *
  * The result intentionally records language evidence, not direct borrowing
  * direction: an `etym/lang/@value` and an etymon `form/@xml:lang` are
  * complementary signals. Raw etymological text and XML structure never enter
  * the Algolia record.
  */
object EtymLanguageProjection {
  private val TeiNamespace = "http://www.tei-c.org/ns/1.0"
  private val XmlNamespace = "http://www.w3.org/XML/1998/namespace"
  private val LanguageTag = "(?i)^[a-z]{2,8}(?:-[a-z0-9]{1,8})*$".r

  def languages(root: Element): Seq[String] = {
    val values = ArrayBuffer.empty[String]

    def localName(element: Element): String =
      Option(element.getLocalName).getOrElse(element.getNodeName)

    def isTei(element: Element, local: String): Boolean =
      element.getNamespaceURI == TeiNamespace && localName(element) == local

    def normalized(value: String): Option[String] =
      Option(value).map(_.trim).filter(_.nonEmpty).filter(LanguageTag.pattern.matcher(_).matches)
        .map(_.toLowerCase(Locale.ROOT))

    def walk(node: Node, insideEtym: Boolean, parentIsEtymonCitation: Boolean): Unit = {
      node match {
        case element: Element =>
          val nowInsideEtym = insideEtym || isTei(element, "etym")
          if (nowInsideEtym && isTei(element, "lang")) {
            normalized(element.getAttribute("value")).foreach(values += _)
          }
          if (nowInsideEtym && parentIsEtymonCitation && isTei(element, "form")) {
            normalized(element.getAttributeNS(XmlNamespace, "lang")).foreach(values += _)
          }

          val isEtymonCitation = nowInsideEtym && isTei(element, "cit") && element.getAttribute("type") == "etymon"
          val children = element.getChildNodes
          (0 until children.getLength).foreach(index => walk(children.item(index), nowInsideEtym, isEtymonCitation))

        case _ =>
      }
    }

    walk(root, insideEtym = false, parentIsEtymonCitation = false)
    values.distinct.sorted.toSeq
  }
}
