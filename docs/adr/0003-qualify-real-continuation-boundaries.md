# Qualify real continuation boundaries before comparing worker outcomes

## Preregistered qualification

Assign each unit to one real interruption and subsequent opportunity to continue. Collapse
multiple checkpoints in the same work episode. Reserve previously examined pilot cases,
authored tasks and known repair fixtures for development. Freeze the held-out case manifest,
scorer and model/tool/runtime configuration before starting any worker. Select cases in
ascending chronological order among those that qualify in each stratum, breaking ties by
the immutable case identifier. Do not replace a case after seeing an outcome.

For each positive, require a historical project and session boundary, a pinned Git commit
available at interruption, and independently verifiable evidence of the accepted next
action or decision. Freeze the permitted history as it existed then, its cutoff, hash and
scope. A later event bearing an earlier observed time alone cannot prove historical availability.
Materialize the exact Git tree before inspecting the arm output. Check the prompt, tracked
source, tests, configuration and documentation for the answer and its equivalent. Exact text
absence alone cannot exclude a readily derivable answer. Record an independent assessment
of Git-only answerability with supporting references privately. A repository that already
settles the question is ineligible for the positive stratum.

Select ten separately corroborated real null boundaries where ordinary Git context suffices
or no prior artifact is relevant. An unjudged result, a prompt with zero retrieval hits, or a
missing file does not qualify a null. Keep independent grader answers, later fixes, graded
identifiers and grading prompts inaccessible to the workers in both strata. A known handoff
ID must not be injected into a tested retrieval arm.

Compare twenty positives and ten nulls using isolated paired workers with the same historical
checkout, task prompt, time/token limits, model and tools. Randomize within-pair arm order with
fixed seed 42. Give only the recall arm optional access to its cutoff-scoped history. Use a
verified offline local execution environment. Grade an independently checkable next action
or artifact, with equivalent answers specified before running. Count exact positive successes
out of 20, both arms' paired wins/losses/ties, and source support. The roadmap target is
at least 15/20 positive continuations. On the ten nulls, measure end-to-end elapsed time per
pair, including retrieval, and compute (total recall time / total baseline time) minus one.
The target is at most 5% overhead. Keep token and tool counts as secondary diagnostics.
Unattempted cases, incomplete arms and infrastructure failures retain explicit denominators.

First inventory locally retained evidence by source class and registration fields. Continue
to a trial only if its answer, independent grader, Git-head audit and frozen corpus can be
verified. Publish only aggregate counts and eligibility reasons. Keep retrieval-only
measurements and retrospective pilot scores separate from worker outcomes. Missing evidence
leaves the target unmeasured.

## Local feasibility audit

The retained checkpoint pilot contained one unique five-case manifest across two frozen run
records. All five cases supplied the selected handoff ID and exposed a later Git revision to
the worker. All five revisions resolved locally and had committer timestamps after their
case's cutoff. Eighteen of 20 expected values appeared literally in shared worker context,
17 appeared in the tracked worker trees, and 15 appeared in the separately cited pre-cutoff
evidence trees. A cited earlier tree does not prove which checkout was active at interruption.
The five remaining literal misses do not establish semantic absence. This pilot measured
checkpoint reconstruction and belongs in the development stratum.

| Other inspected evidence              |                                                  Available | Qualified held-out positives | Qualified nulls |
| ------------------------------------- | ---------------------------------------------------------: | ---------------------------: | --------------: |
| Known repository repairs              | 17 repairs, 12 clusters, four qualifying technical graders |                            0 |               0 |
| Paired historical relevance judgments |                 30 prompts, 164 labeled prompt/event pairs |                            0 |               0 |

The repair inventory records zero accepted actions and has no staged historical evidence
corpus. The relevance labels grade individual snippets. They supply neither an independently
accepted next action nor a null case with established Git-only answerability. The audit checked
the project's tracked evaluation records and its locally retained evaluation collections.
It makes no claim about unregistered interruptions elsewhere.

**Zero of 20 required positive pairs and zero of ten required null pairs qualified for a worker
run.** No model was invoked. Positive success and null overhead are both unmeasured. The
separate existing acceptance gate also requires a same-model ordinary handoff/transcript-search
comparison with equal context budgets, 20 adjudicated candidates, and at least three useful
actions it missed. A future positive run against the Git-only control above would still require
that additional comparison and adjudication. [Existing comparison protocol](../continuation-comparison-protocol.md)

Reproduce the pilot exposure counts offline with trusted local checkouts for the manifest's
referenced repositories. The command reads immutable Git trees, disables lazy Git fetches
and prints numeric aggregates. Exact literal matches are case-sensitive in Git and
case-insensitive in the supplied shared context.

```bash
python3 scripts/evaluation/continuation_feasibility.py --frozen /private/study/frozen.json \
  --repo /local/checkouts/project
python3 -m unittest discover -s scripts/evaluation -p 'test_*.py'
```
