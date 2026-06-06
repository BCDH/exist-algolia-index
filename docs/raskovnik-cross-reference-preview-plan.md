# Raskovnik Cross-Reference Preview Indexing Plan

## Issues to address

- some cross-references in GE.RKMD point to VSK.SR, for instance Драгић → Дра̀гић. This wouldn't be useful in the dropdown.
- also, in GE.RKMD.cyulav_d2e731898.xml, we have `<ref target="#GE.RKMD.ћула2"><rs type="previousWord">претходну реч</rs>
</ref>`; this wouldn't be useful

## Summary

Raskovnik autocomplete currently builds dropdown previews from definitions and
translations. That leaves cross-reference-only entries without preview text.

The planned fix is to add a dedicated Algolia field for structured
cross-reference lemma targets and use that field as a frontend fallback after
definitions and translations.

Recommended Algolia attribute:

```xml
<attribute name="xr" path="//tei:xr/tei:ref//tei:rs[@type = 'lemma']"/>
```

This belongs in both Raskovnik backend index config copies:

- `data-core/src/main/xar-resources/collection.xconf`
- `scripts/index-profiles/default.xconf`

## Audit Findings

Cross-references are not always inside `tei:sense`. A sense-only path would miss
useful entries, especially in `GE.RKMD` and `MBRT.RDG`.

Audited generated pcified backend resources on 2026-06-03:

- total entries: 84,846
- entries with current preview fields: 61,945
- entries missing current preview fields: 22,901
- entries with cross-references: 42,055
- preview-less entries with cross-references: 20,613

Preview-less entries covered by lemma-only structured cross-reference targets:

- `GE.RKMD`: 3,160
- `MBRT.RDG`: 1,120
- `MZ.RGJS`: 1,050
- `VSK.SR`: 14,515

`VSK.SR` gets full coverage for the relevant structured xref-only entries with
`rs[@type = 'lemma']`.

## Rationale

Use a descendant path under each Algolia root object:

- it catches entry-level and sense-level xrefs
- it avoids depending on dictionary-specific wrapper placement
- it matches the plugin's supported simple path grammar

Use `rs[@type = 'lemma']`, not whole `xr` or whole `ref` text:

- whole `xr` includes noisy prose notes such as `GE.RKMD` negative/external notes
- whole `ref` can concatenate lemma, homonym, and sense-number text
- lemma-only values are enough for the dropdown preview use case
- the `vide` versus `cf` distinction is intentionally ignored

Keep existing fields unchanged:

- `d` remains `tei:sense/tei:def`
- `t-de` and `t-la` remain translation fields
- Lucene `xr-lex` remains unchanged

## Frontend Follow-Up

After the backend index field is deployed and reindexed, the frontend
autocomplete should retrieve `xr` and use it only as a preview fallback.

Preview order:

- `VSK.SR`: `d`, `t-de`, `t-la`, `xr`
- other dictionaries: `d`, `xr`

The arrow separator remains a frontend rendering concern. The indexed `xr`
field should contain only target lemma text.

## Validation

Validate the backend XConf files after editing:

```bash
xmllint --noout data-core/src/main/xar-resources/collection.xconf
xmllint --noout scripts/index-profiles/default.xconf
```

Deploy the updated data-core/index configuration to staging and reindex the
dictionary data collection:

```text
/db/apps/raskovnik-data/data
```

A narrower dictionary-only reindex is acceptable only after the config is
already deployed and the target dictionary data alone changed.

Representative Algolia records to inspect after reindex:

- `VSK.SR.бадјава` should include `xr: "бадава"`
- `VSK.SR.аар` should include `xr: "ахар"`
- `MBRT.RDG.ала_да` should include `xr: "ала"`
- `MZ.RGJS.абење` should include `xr: "аби(ти)"`
- `GE.RKMD.абаџија` should include `xr: "а̏баџија"`
