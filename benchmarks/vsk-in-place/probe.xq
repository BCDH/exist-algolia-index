xquery version "3.1";
import module namespace util="http://exist-db.org/xquery/util";
import module namespace ft="http://exist-db.org/xquery/lucene";
import module namespace range="http://exist-db.org/xquery/range";
import module namespace ngram="http://exist-db.org/xquery/ngram";
declare namespace tei="http://www.tei-c.org/ns/1.0";
declare variable $uri as xs:string external;
declare variable $id as xs:string external;
declare variable $old-norm as xs:string external;
declare variable $neighbor-ids as xs:string external;

declare function local:ids($nodes as node()*) as array(*) {
  array { sort(distinct-values($nodes/ancestor-or-self::tei:entryFree[1]/@xml:id ! string(.))) }
};

declare function local:field-keys($d as document-node(), $field as xs:string) as map(*) {
  let $keys := sort($d ! ft:index-keys-for-field($field, (),
      function($key, $data) { concat($key, ":", string-join($data ! string(.), ",")) }, 250000))
  return map { "count": count($keys), "sha256": util:hash(string-join($keys, "&#10;"), "SHA-256") }
};

let $d := doc($uri)
let $entry := id($id, $d)
let $orth := $entry/tei:form[@type="lemma"]//tei:orth[@norm][1]
let $indexed := $d//tei:form[@type="lemma"]//tei:orth/@norm
let $terms := distinct-values(($old-norm, "по̀ткупље", "та̀ван", "таван", "тестизменапојмаа", "тестизменапојмаб", "поткупљати", "поткупљивање", "аар"))
let $lookup := map:merge(for $t in $terms
  return map:entry($t, map {
    "lemma": local:ids(ft:query-field("lemma", $t)),
    "definition": local:ids(ft:query-field("def", $t)),
    "crossReference": local:ids(ft:query-field("xr-lex", $t)),
    "entryContent": local:ids(ft:query-field("entry-content", $t)),
    "range": local:ids(range:eq($indexed, $t)),
    "ngram": local:ids(ngram:contains($indexed, $t))
  }))
let $xml := serialize($d, map { "method": "xml", "indent": false() })
return serialize(map {
  "resource_sha256": lower-case(util:hash($xml, "SHA-256")),
  "entry_count": count($d/tei:TEI/tei:text/tei:body/tei:div/tei:entryFree),
  "entry_norm": string($orth/@norm),
  "entry_sha256": lower-case(util:hash(serialize($entry, map { "method": "xml", "indent": false() }), "SHA-256")),
  "nearby": array { for $kid in tokenize($neighbor-ids, "\s+") return id($kid, $d)/@xml:id ! string(.) },
  "lucene_inventory": map:merge(for $field in ("lemma", "def", "xr-lex", "entry-content")
                                 return map:entry($field, local:field-keys($d, $field))),
  "lookup": $lookup
}, map {"method":"json", "indent":true()})
