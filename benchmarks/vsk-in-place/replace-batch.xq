xquery version "3.1";
declare variable $uri as xs:string external;
declare variable $fragment as xs:string external;
let $d := doc($uri)
let $replacement := parse-xml($fragment)/*/*
let $ids := $replacement/@xml:id ! string(.)
let $q := QName("http://www.tei-c.org/ns/1.0", "entryFree")
return
  if (empty($ids) or count(distinct-values($ids)) ne count($replacement)
      or not(every $new in $replacement satisfies node-name($new) eq $q)
      or not(every $k in $ids satisfies (count(id($k,$d)) eq 1 and node-name(id($k,$d)) eq $q)))
  then error(xs:QName("local:ENTRY"), "expected unique stable IDs matched to stored entries")
  else for $new in $replacement
    return update replace id(string($new/@xml:id), $d) with $new
