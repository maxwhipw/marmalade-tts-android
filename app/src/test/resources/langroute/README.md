# Language-routing fixture (#44)

What `test/langroute_eval.ts` measures routing on: text that reaches an
English-only engine (pocket) with no language, on an English machine. An
English fragment routed to another language is a misroute; a foreign one
must still be routed.

It rebuilds the two blind reviews' test sets of 2026-11-03 (their corpora
were deleted with their scratch), from their notes: the same categories,
the same six template frames, and every example quoted in the notes and in
issue #44. The lines were written by agents that never saw the detector or
the routing policy, and nothing was filtered by how it scores.

| file | what |
|---|---|
| `en/short_replies.txt` … `en/technical.txt` | review A's categories: short replies, assistant replies, technical, status phrases, proper nouns, products, loanwords (with review B's handwritten kinds folded in) |
| `en/frames.json` | review B's 6 frames × 210 fillers (plain, tech, product, place, person, food), expanded at load |
| `en/replies.json` | English multi-fragment replies, many with names and short fragments |
| `foreign/<lang>.txt` | 24 sentences each in es fr it pt de ja zh, 6 of them short |
| `replies/quoted.json` | English replies that quote one foreign sentence, `[lang, text]` per fragment |
| `replies/foreign.json` | fully foreign multi-fragment replies, each with a short fragment |

One line per fragment; `#` lines are comments. A quarter of everything is
held out by an FNV-1a hash of its text (`split` in the eval script): tune
on the rest, report the held-out numbers apart, and never read held-out
misroutes while tuning.
