# VSK.SR in-place indexing rollout plan

The plugin change was committed locally as `e1902d6` on `fix/in-place-update-indexing`. It detects committed XML updates without requesting a whole-document native reindex. The Algolia worker still reads the changed XML after commit and diffs its projected records. No release, merge, or deployment behavior has changed.

## Findings

The crossover was **around 6,000 changed entries** for VSK.SR, a dictionary with 46,967 entries. Each pair applied the same edits either in one in-place transaction or in one upload of the entire XML. Times below are elapsed seconds through the offline fake Algolia queue, including the native eXist commit.

| Host | Edits | In place | Full upload | Result |
| --- | ---: | ---: | ---: | --- |
| Mac | 5,500 | 211 | 219 | In place won by 8 s |
| Mac | 6,000 | 213 | 207 | Two trials split their winners |
| Mac | 7,000 | 227 | 203 | Full upload won by 24 s |
| Vukomat | 5,000 | 469 | 542 | In place won by 72 s |
| Vukomat | 6,000 | 528 | 526 | Effectively tied through the queue |
| Vukomat | 6,500 | 566 | 533 | Full upload won by 33 s |

At 6,000 edits, native commit times on the Mac were roughly 148 seconds either way. On Vukomat, they were 411 seconds in place versus 401 for a full upload. The hosts were compared separately. All eight usable pairs matched on stored XML, representative native search results, and Algolia record changes. In-place runs visited only the edited entries. One Mac pair interrupted by sleep was excluded.

## Decision and handoff

- **5,000 entries is a provisional ceiling for VSK.SR-style replacements**, not a production setting or a universal threshold. Only use the in-place path when the difference is confined to replacements of existing entries with stable XML IDs. Keep full upload for larger batches or changes to entry membership, order, document context, or indexing rules. Keep the existing deployment path until the new server has been tested.
- [ ] **When the replacement server is ready, rerun the benchmark there before choosing a production cutoff.** Use the [versioned offline harness](../../benchmarks/vsk-in-place/README.md), rebuild the seed on the new host, and compare the same edits starting at 1,000, 5,000, 5,500, 6,000, and 6,500. Test one matched pair per size and reverse the order for repeats near the decision boundary. If the new crossover falls outside that range, extend the sizes on the relevant side.
- Record time to commit and time through the fake queue separately. Verify XML, native index scope and results, and Algolia record parity before interpreting the timings. Choose a ceiling comfortably below the new server's crossover and keep full upload as the fallback. Record the accepted ceiling and the new-server results here before wiring it into deployment.
