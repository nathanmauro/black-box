# Open-loop replay

An agent ends a session by leaving a handoff with a list of open loops: work that is not finished.
The next handoff replaces that list. The replay shows what happens to the loops in between, by
running recorded handoffs through five sets of rules. This page explains the rules, why open loops
now have stable ids, and why copying them forward is off by default. For how to use ids, see
[Open loops keep their ids](agent-integration.md#open-loops-keep-their-ids).

## The problem

A new handoff seldom repeats the earlier list word for word, and without accounting nothing records
why a loop is gone. Absent does not mean lost. An omitted loop can be:

- reworded in the next handoff,
- finished, without anyone saying so,
- no longer relevant, or
- still open, and missing from the handoff.

Only the last one loses work, and the text alone does not tell them apart. Copying every unmentioned
loop forward catches it, but also keeps the old wording of every reworded loop open beside the new
one.

## The five sets of rules

Each replays the same handoffs through the handoff capture service, in memory.

| Rules | A loop the next handoff leaves out | What to expect |
| --- | --- | --- |
| A. As recorded, no accounting | disappears | Short lists, and no record of why a loop is gone |
| B. Carry all, no ids | is copied forward | Nothing is lost, but reworded loops stay open twice and lists keep growing |
| C. Ids, set aside (default) | is set aside under its id | Short lists, and every absent loop has a recorded outcome |
| D. Carry, capped | is copied up to the cap, the rest set aside | Copies stop at the cap; reworded loops can still stay open twice |
| E. Carry, capped, rewords by id | as D, but a rewording names the old loop's id | No loop open twice, as long as agents send ids |

## How to read it

- **C does not recognize rewordings.** It ends the double listing by not copying loops forward. The
  old wording moves to the set-aside list, which therefore holds old wordings of work that is still
  open under new words, and work that was finished without being closed. That list is a place to
  look, not a to-do list.
- **The count of rewordings is an estimate.** It pairs an absent loop with a loop on the new handoff
  whose text is at least 0.6 similar. Looser rewordings are missed, and two different jobs described
  in like words are counted.
- **E is a model.** Handoffs recorded before ids existed contain none, so E assumes an agent sends
  the right id for exactly the pairs the replay counts.
- **"Flagged" loops** contain words such as "waiting on" or "needs approval" that suggest a person has to
  act. It is a keyword match, not a judgment.
- **Histories differ.** The script below measures yours.

## What changed from the first design

The first design was to copy loops forward and let ids remove the duplicates. That relies on agents
sending ids, which nobody has measured. Setting loops aside keeps the same guarantee, that no loop
disappears without a record, and does not depend on it: an agent that ignores ids gets a clean
handoff and a recoverable list.

Three details follow from that:

- **Ids are derived, not assigned.** An id is a hash of the handoff that first stated the loop and its
  words there. Every stored loop already has one, so there is no migration.
- **Ids stay out of the loop's text.** `openLoops` is still a list of plain strings, so existing
  readers are unaffected.
- **Expiry only changes the listing.** Loops from a session quiet for 168 hours are listed as expired
  instead of open. Activity under another source with the same client session id counts toward
  that session's last activity. Nothing is deleted.

## Run it

```bash
scripts/replay-open-loops.sh
```

This replays a small invented history and prints a table of counts; the same test runs in `mvn test`. To
measure your own history, point it at a backup copy of the database, not the one in use:

```bash
scripts/replay-open-loops.sh --db /path/to/backup.db --hours 72
```

The database is opened read-only and the report contains counts only. If you specify
`--report`, choose a path whose output and `.log` are separate from the input database and
its SQLite sidecar files. Replay replaces both outputs and refuses a collision with the input.
`--checkpoint-pattern` takes the
same regular expression as `SBA_HANDOFF_CHECKPOINT_PATTERN`; `--flag-pattern` sets the words behind
the "flagged" row.

## Not yet known

- Whether agents will send ids. The tool descriptions ask for them and every reply returns them, but
  no live trial has run. It decides how useful the set-aside list is and whether carrying is worth
  turning on.
- Whether the server should suggest a likely match when a new loop resembles one it is setting aside.
  It does not do this today.
