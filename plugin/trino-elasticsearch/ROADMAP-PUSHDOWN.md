# Elasticsearch Connector Pushdown Roadmap

This roadmap tracks the staged implementation of the Elasticsearch connector pushdown architecture. A stage is not considered complete until its implementation-specific tests and connector-level checks pass.

The roadmap is organized around permanent architectural foundations. Later phases may extend coverage, add strategies, or optimize implementations, but must not invalidate or replace the architectural contract established by an earlier phase.

## Delivery rules

1. Work on a feature branch; never implement directly on `master`.
2. Keep each stage reviewable and independently testable.
3. Every behavior change must include regression tests covering exact SQL semantics and generated Elasticsearch behavior.
4. Prefer exact pushdown. Candidate-only pushdown must retain the Trino residual predicate. Approximate pushdown is allowed only behind explicit UNSAFE opt-in and must be marked as approximate in the Remote Predicate IR.
5. Dynamic filters must be exact: join re-checking can remove false positives but cannot recover rows lost to approximate false negatives.
6. Avoid Elasticsearch scripts for generic predicate pushdown unless there is no index-native equivalent and the performance/correctness trade-off is demonstrated.
7. Keep upstream contribution in mind, but fork development correctness and architectural continuity take precedence over minimizing PR scope.
8. **No throwaway phase architecture.** Every roadmap phase must implement against the intended long-lived architecture. A phase must not introduce a temporary representation, API, execution path, planner abstraction, or compatibility mechanism with the expectation that a later phase will replace it. Later phases may extend, specialize, optimize, or generalize an earlier design, but must not invalidate or supersede its architectural foundation.
9. If a planned later capability reveals that the current architecture cannot support it cleanly, stop implementation and revise the roadmap and architecture first. Fix or generalize the current foundation before marking the phase complete; do not knowingly ship an intermediate design solely to unblock the next phase.
10. Compatibility bridges are allowed only when required to coexist with legacy state or an external interface that cannot be migrated atomically. Such bridges are migration boundaries, not target architecture: new roadmap phases must not build new functionality on top of a bridge that is already planned for removal.
11. Before implementation of each phase, the planner must verify architectural continuity: identify the permanent abstractions the phase uses, show how subsequent known phases extend them, and explicitly reject any design whose planned lifecycle is “implement now, replace later.”
12. A phase is not complete merely because CI is green. Its architectural invariants, SQL semantics, Elasticsearch semantics, residual behavior, failure behavior, and resource lifecycle must be explicitly tested.

## Permanent architectural foundations

These abstractions are the long-lived architecture for all remaining phases.

### 1. Remote Predicate IR is the canonical remote filter representation

```text
Connector predicate sources
├── TupleDomain / Domain
├── ConnectorExpression
├── dynamic filters
└── future predicate-producing planner features
             │
             ▼
Predicate translation rules
             │
             ▼
Remote Predicate IR
├── And
├── Or
├── Not
├── Enforced
│   └── EXACT / PREFILTER / APPROXIMATE
├── Term
├── Terms
├── Range
├── Prefix
├── Regexp
├── MatchPhrase
├── MatchPhrasePrefix
└── Exists
             │
             ▼
Elasticsearch DSL renderer
```

New predicate functionality must target this IR. No new parallel regex/prefix/domain maps or synthetic-domain transport mechanisms may be introduced.

### 2. Translation result separates remote work from residual correctness

Predicate translation must preserve, as one semantic result:

```text
Translation result
├── remote predicate, when available
├── exactness / enforcement
├── residual requirement
└── reason/capability metadata needed for diagnostics
```

The exact Java shape may evolve while the phase is being designed, but once P1.2 starts implementation the chosen translation-result contract is permanent. Later phases consume or extend it; they must not replace it with a second planner model.

### 3. Boolean composition is semantic, not syntactic

Top-level SQL boolean composition and array-element lambda composition are different semantic scopes.

```text
Document scope
contains(tags, 'a') AND contains(tags, 'b')
    -> two independent Term predicates may match different array elements

Same-element scope
any_match(values, x -> x > 10 AND x < 20)
    -> both conditions must hold for the same logical array element
```

The planner must never flatten these scopes into a representation that changes semantics. `ElasticsearchArrayPredicateTranslator` remains responsible for proving same-element safety before lowering an `any_match` predicate to the general Remote Predicate IR.

The same rule applies to ranges. Independent document-scope ranges on one Elasticsearch field must remain independent because different remote values may satisfy different clauses. Range fusion is legal only after an abstraction proves same-value/same-element scope.

### 4. Table-handle remote predicate state remains authoritative

`ElasticsearchTableHandle` remote predicate state is the durable planner-to-execution contract. Limit, TopN, aggregation, projection, statistics, and scan planning must preserve or deliberately consume that state; none may silently ignore it.

### 5. Execution strategy is a stable abstraction before alternative pagination is added

Scroll, PIT + `search_after`, and any future search execution mode must be implementations of one stable search-execution lifecycle rather than successive replacements.

```text
Search execution contract
├── open
├── request next page
├── decode hits
├── account rows/bytes/requests
├── cancellation
├── retry/failure classification
└── close resources

Implementations
├── Scroll strategy
└── PIT + search_after strategy
```

The existing Scroll path becomes the first implementation of the permanent strategy contract. PIT is added as another implementation only after benchmark and compatibility evidence.

### 6. Observability is emitted from permanent planner/execution models

Do not add temporary log-only instrumentation that later has to be replaced by metrics. P1.3 establishes one diagnostic/event model consumed by logs, metrics, tests, and future troubleshooting surfaces.

## Architectural continuity matrix

| Permanent foundation | Established/strengthened in | Extended by later phases |
| --- | --- | --- |
| Remote Predicate IR | P0 | P1.2, P1.3, P2 statistics |
| Predicate translation result and residual contract | P1.2 | P1.3 diagnostics, future predicate rules |
| Same-element array semantic boundary | P1.1/P1.2 | future exact array-lambda coverage |
| ElasticsearchTableHandle remote planning state | P0 | P1.2, P2 |
| Pushdown diagnostics/event model | P1.3 | P1.4 execution metrics, P2 aggregation/statistics metrics |
| Search execution strategy/lifecycle | P1.4 | P2 LIMIT/TopN early termination and future execution strategies |
| Common resource/accounting contract | P1.4 | P2 aggregation and statistics execution |

If a proposed implementation cannot fit this matrix without replacing a foundation, update the architecture first and do not begin coding.

## Test gate used for every implementation stage

The active backend matrix is Elasticsearch 8 and 9. Run the narrowest unit tests
first, then the connector module checks before marking a stage complete. The
current protocol is [TESTING-PUSHDOWN.en.md](TESTING-PUSHDOWN.en.md); ES7 is excluded
from the active regression gate:

```bash
./mvnw -pl :trino-elasticsearch -Dtest=<affected-test-class> test
./mvnw -pl :trino-elasticsearch airstyle:check
./mvnw -pl :trino-elasticsearch '-Dtest=Test*,!TestElasticsearch7*' test
```

GitHub CI must be green before a phase is marked complete. CI failures must be traced to their actual source; formatting, compile, planner, semantic, integration, and runtime failures are not interchangeable.

## Expression coverage expansion: Elasticsearch 8 and 9

The implementation covers the function families together, including regex. It
extends the typed expression compiler, permanent Remote Predicate IR,
EXACT/PREFILTER/residual contract, mapping proofs, request budgets, and existing
SCROLL/PIT strategies. Native predicates remain preferred. No persistent index
mapping changes or cluster-wide regex-script setting changes are required.

| Work item | Implementation | Conservative boundary |
| --- | --- | --- |
| Typed function signatures | Shared registry for math/logarithms, bitwise, binary, literal regex, JSON and fixed temporal formats | Unknown overloads remain local with a diagnostic reason |
| Casts and nullable control flow | Typed casts, TRY_CAST, lazy TRY/CASE/COALESCE, single-evaluation LET, multi-column expressions | SQL errors and resource/equivalence guards remain distinct; non-deterministic bodies stay local |
| Native regex | Bounded parser translating supported syntax to Lucene automata, with differential Joni/RE2J tests | Unsupported grammar stays local; end-anchor supersets retain residuals; approximate shorthand needs UNSAFE |
| JSON/binary/parsing/formatting | Bounded adapters integrated with the same compiler | Flat JSON paths, literal regex operations and fixed formats only; unsupported contexts retain SQL evaluation |
| Computed projections | Request-scoped runtime fields with typed decoder descriptors | Only supported non-throwing scalar results; aggregation/sort/filter eligibility is not inferred from a synthetic column |
| Diagnostics and gates | Signature/context/resource reasons, ES9 suites, ES8/ES9 CI matrix and optional benchmark | ES7 is excluded from active testing |

The 2026-12-03 review corrections preserve SQL evaluation order through TRY and
strict function arguments, reject ambiguous chained regex ranges, round temporal
formatting consistently with Trino, retain unsupported time-zone offset errors,
and disable keyword expression pushdown under index-level `ignore_above`.
The dated regression evidence is recorded in the testing document.

Validation follows [TESTING-PUSHDOWN.en.md](TESTING-PUSHDOWN.en.md). The test audit keeps
predicate composition, source-value/mapping proofs, malformed scalar shape
errors, resource ownership, query-shape restrictions and serialization contracts.
The retired regex scanner tests now exercise the parser's semantic contract.
Multi-column tests now verify both shared compilation and preservation of
independent native branches. Core tests cover TRY translation and predicate
eligibility, including rejection of non-deterministic bodies. Runtime acceptance
compares results with pushdown disabled on ES8/ES9 under SCROLL and PIT.

Local results and remaining CI gates are recorded with the validation commands in
the testing document; implementation does not imply that every overload or regex
grammar is eligible for remote execution.

---

# P0 — Predicate Pushdown Foundation

**Status:** COMPLETE — GREEN

P0 established the permanent Remote Predicate IR, native `terms`, primitive-array exact pushdown, exact dynamic-filter planning, and rule-based predicate migration.

## P0.1 — Remote Predicate IR

**Status:** COMPLETE — FULL TEST GATE GREEN

Completed capabilities:

- [x] Immutable/sealed Remote Predicate IR.
- [x] Elasticsearch DSL renderer.
- [x] EXACT / PREFILTER / APPROXIMATE enforcement metadata.
- [x] Optional remote predicate state in `ElasticsearchTableHandle`.
- [x] Boolean IR composition.
- [x] Table-handle serialization/round-trip coverage.
- [x] Legacy predicate state canonicalized into IR at the compatibility boundary.

Permanent invariant: all new remote predicates use the IR; no new legacy predicate maps are introduced.

## P0.2 — Native Elasticsearch `terms`

**Status:** COMPLETE — FULL TEST GATE GREEN

- [x] Single discrete value -> `Term`.
- [x] Multiple discrete values -> `Terms`.
- [x] Numeric, boolean, timestamp/date, keyword and safe `.keyword` values.
- [x] Large `IN (...)` no longer expands into bool-clause-per-value queries.
- [x] Residual retained whenever exact semantics are not guaranteed.

## P0.3 — Primitive Array Exact Pushdown

**Status:** COMPLETE — FULL TEST GATE GREEN

- [x] `contains(array, constant)` exact membership.
- [x] `arrays_overlap(array, constant_array)` exact membership.
- [x] Numeric, boolean, timestamp, IP, keyword, and safe `text.keyword` element types.
- [x] NULL/empty-array/source-NULL-element regression coverage.
- [x] Whole-array equality, positional access, sequence/cardinality operations, and analyzed-text-only membership remain residual when semantics are not provably equivalent.

## P0.4 — Dynamic Filter Planner

**Status:** COMPLETE — INTEGRATION GATE GREEN

```text
DynamicFilter
├── single exact value -> Term
├── exact set -> Terms / batched Terms
├── exact range -> Range
├── analyzed/approximate field -> no remote dynamic filter
└── excessive/unsafe -> bounded fallback
```

- [x] Configurable value, batch, and request-byte bounds.
- [x] >1,000-value coverage.
- [x] Join integration proving dynamic filtering reaches Elasticsearch and reduces source input.
- [x] Approximate analyzed-text dynamic filters are prohibited.

## P0.5 — Rule-based Predicate Migration

**Status:** COMPLETE — FULL TEST GATE GREEN

- [x] Exact discrete domain.
- [x] Range domain.
- [x] Exact LIKE/prefix.
- [x] Analyzed-text LIKE.
- [x] `starts_with`.
- [x] `substr` / `substring` prefix recognition.
- [x] `regexp_like`.
- [x] `contains`.
- [x] `arrays_overlap`.
- [x] Multiple regexp predicates can coexist in IR without map collisions.
- [x] Remote predicates survive limit/aggregation handle rewrites.

Statistics fallback for filtered handles is treated as a permanent correctness fallback: when exact filtered statistics cannot be produced, the connector may return conservative/unknown statistics. P2 extends exact statistics coverage using the same Remote Predicate IR; it does not replace this fallback policy.

## P0 final validation

Validated on PR #15 with the complete P0 test gate and GitHub CI green.

---

# P1 — Complete the Permanent Predicate and Execution Architecture

## P1.1 — `any_match` Primitive Array Pushdown

**Status:** COMPLETE — MERGED

Merged by PR #16 as commit `11829ce9e686566000d22667d8554fd3c58b8b35`.

Supported exact forms:

- [x] `any_match(a, x -> x = constant)` -> `Term`.
- [x] `any_match(a, x -> x IN (...))` -> `Term` / `Terms`.
- [x] Numeric/timestamp range predicates -> `Range`.
- [x] Exact lambda `OR` when every branch is independently exact.
- [x] Lambda `AND` only when same-element semantics can be represented safely, including fused range constraints.

Permanent invariant: same-element lambda semantics are proven inside the array predicate translator before lowering to document-level Remote Predicate IR. General P1.2 boolean composition must not bypass this boundary.

---

## P1.2 — Predicate Composition and Translation Contract

**Status:** COMPLETE — MERGED — GREEN

### Objective

Complete the permanent planner contract that composes independently translated predicates while preserving residual and enforcement semantics. This is not an `AND`-only implementation that will later be replaced by an `OR` planner; AND, OR, normalization, and residual decisions are operations of the same permanent composition layer from the beginning.

### Permanent architecture established in this phase

```text
Connector predicate
       │
       ▼
Predicate-specific translation rules
       │
       ▼
Translation result
├── Optional<RemotePredicate>
├── enforcement/exactness
├── compatibility remaining
├── planner-owned residual
└── diagnostics reason/capability
       │
       ▼
Boolean composition
├── AND
├── OR
├── normalization
└── NOT residual until exact semantics are proven
       │
       ▼
ElasticsearchTableHandle.remotePredicate
```

The chosen translation-result and composition APIs are permanent and will be consumed directly by P1.3 diagnostics and future predicate rules.

### P1.2a — Define translation-result invariants

- [x] One result type represents remote predicate plus residual/enforcement information.
- [x] EXACT means the translated subtree can be authoritative for that SQL subtree.
- [x] PREFILTER always retains the necessary Trino residual and requires a no-false-negative remote candidate.
- [x] APPROXIMATE is allowed only under explicit UNSAFE semantics and remains marked in IR.
- [x] Unsupported translation is a first-class outcome, not `null`/special-case behavior spread through `applyFilter`.
- [x] Compatibility `remaining` and planner-owned `residual` are distinct; legacy code cannot retry a planner-owned rejection.
- [x] Same-element array safety remains encapsulated in the array translator.

### P1.2b — AND composition

Examples:

```sql
name LIKE '%ngô%' AND name LIKE '%văn%'
contains(tags, 'a') AND contains(tags, 'b')
status = 'ACTIVE' AND score >= 10
```

Required behavior:

- [x] Compose independent document-scope remote predicates under IR `And`.
- [x] Preserve each subtree's enforcement/residual semantics.
- [x] Flatten nested `And` nodes.
- [x] Remove identity/single-child boolean nodes.
- [x] Preserve independent same-field ranges at document scope; fuse ranges only in a translator that has explicit same-value proof.
- [x] Never reinterpret top-level multi-valued-field conjunction as same-element `any_match` semantics.

### P1.2c — OR composition

Examples:

```sql
status = 'ACTIVE' OR status = 'PENDING'
name LIKE '%foo%' OR name LIKE '%bar%'
```

Required behavior:

- [x] Compose OR only when every branch has a remote predicate that cannot introduce false negatives for the SQL OR, unless explicit UNSAFE approximation semantics apply to every approximate branch.
- [x] If one OR branch is untranslatable and no safe candidate exists for it, keep the entire OR subtree residual rather than pushing only the translatable branch.
- [x] Flatten nested `Or` nodes.
- [x] Canonicalize same-field exact `Term`/`Terms` OR into `Terms` when semantics and request-size limits allow.
- [x] Preserve enforcement metadata through OR composition.
- [x] Keep the complete SQL OR residual whenever PREFILTER participates.

Correctness invariant:

```text
A OR B
A translatable, B not translatable
=> remote A alone is NOT a valid prefilter
=> keep the OR subtree residual unless a no-false-negative candidate exists for every branch
```

### P1.2d — NOT semantics

NOT is part of the permanent composer API, but production lowering is enabled only for forms with proven SQL three-valued-logic equivalence.

- [x] Treat SQL NULL/missing/multi-valued semantics as an explicit proof requirement before remote NOT is enabled.
- [x] Record that naive Elasticsearch `must_not` is insufficient when missing fields can change SQL three-valued logic.
- [x] Do not enable an exact NOT form without proof and acceptance coverage; no temporary NOT lowering is introduced.
- [x] Unsupported/unproven NOT is a planner-owned residual outcome of the same permanent composer API.

### P1.2e — Planner cleanup

- [x] `RuleBasedElasticsearchMetadata.applyFilter` orchestrates the permanent planner and isolated compatibility boundary rather than implementing boolean predicate rules itself.
- [x] No new synthetic `TupleDomain` bridge is used for new predicates.
- [x] No new parallel regex/prefix/full-text maps are introduced as P1.2 architecture.
- [x] Existing compatibility state is canonicalized at the boundary and is not used as a foundation for P1.2 functionality.
- [x] Dead synthetic full-text lowering retained only for historical tests was removed.

### Required tests

Unit:

- [x] Translation-result invariants.
- [x] EXACT/PREFILTER/APPROXIMATE composition matrix.
- [x] AND/OR normalization.
- [x] Partial-OR rejection.
- [x] Same-field range scope safety: independent document-scope ranges are preserved; P1.1 same-element fusion remains isolated.
- [x] Document-scope vs same-element array regression.
- [x] Unproven NOT remains residual so Trino preserves NULL/missing semantics.
- [x] SAFE candidate losslessness and legacy-bypass regression.

Planner:

- [x] Correct residual retained/removed.
- [x] Table handle contains the expected composed IR.
- [x] Repeated `applyFilter` calls compose with existing handle predicates rather than replacing them.
- [x] Repeated `applyFilter` does not incorrectly fuse independent same-field document-scope ranges.

DSL:

- [x] IR renders to one deterministic Elasticsearch bool tree.
- [x] Large `Terms` normalization respects request limits.

ES7/ES8 integration coverage implemented:

- [x] Same-field full-text AND under explicit UNSAFE semantics.
- [x] Same-field exact AND.
- [x] Exact OR.
- [x] Mixed translatable/untranslatable OR remains correct.
- [x] Array membership conjunction.
- [x] `any_match` same-element regression.
- [x] NULL/missing documents through cumulative acceptance coverage.
- [x] Result comparison against Trino query semantics.
- [x] Custom lowercase + asciifolding analyzer regression proving SAFE cannot use a lossy remote candidate.

### P1.2 completion gate

P1.2 is complete only when the composition API is suitable unchanged for P1.3 diagnostics and future predicate translators. The architecture audit concludes that P1.3 can consume `ElasticsearchPredicateTranslation`, reason codes, enforcement, composer decisions and Remote Predicate IR without replacing the model.

Merged by PR #21 as commit `0abd8631f3feb92839e5d9f54f3dfcebf566e63c`. The focused composition tests, AirStyle, complete `:trino-elasticsearch` module, ES7/ES8 integration suites, Error Prone checks, and GitHub CI passed on the merged implementation.

---

## Production-stable predicate baseline

**Status:** COMPLETE — RELEASE HARDENING GREEN

```text
P0 Remote Predicate IR and exact pushdown foundation
 + P1.1 same-element any_match semantics
 + P1.2 permanent translation/composition contract
 + isolated catalog-wide metadata test architecture
 ---------------------------------------------------
 PRODUCTION-STABLE BASELINE
```

Catalog-wide and intentionally invalid metadata tests have single ownership in `BaseElasticsearchMetadataTest`. The ES7 and ES8 metadata suites each use an isolated Elasticsearch server and `SAME_THREAD` execution. Normal ES7 and ES8 connector suites remain parallel and retain the full predicate-test hierarchy.

`BaseElasticsearchParallelConnectorTest` exists only to suppress the two catalog-wide information-schema tests inherited from Trino's generic `BaseConnectorTest`; connector-specific metadata implementations are not duplicated in the normal connector hierarchy.

This release boundary does not include runtime observability, metrics, execution lifecycle changes, alternative search strategies, decoder refactoring, or aggregation/statistics redesign. Those remain separate post-baseline phases.

---

## P1.3 — Permanent Pushdown Diagnostics and Observability

**Status:** COMPLETE — IMPLEMENTATION GATE GREEN

Implementation is in PR #24 on `feature/elasticsearch-p1.3-observability`.
The [phase design and release audit](P1.3-OBSERVABILITY-DESIGN.md) tracks the
architectural contract, verified hardening checkpoints, and remaining gates.
Implementation and local release checks pass. Release tagging must use a final
candidate whose documentation and exact SHA also pass CI.

### Objective

Create one durable diagnostics/event model emitted from the permanent translation, composition, rendering, and execution contracts. Logs and metrics are consumers of this model; they are not separate instrumentation architectures.

### Permanent diagnostic model

```text
Pushdown diagnostics
├── input predicate category
├── translation outcome
├── enforcement: EXACT / PREFILTER / APPROXIMATE
├── residual retained/removed
├── normalization decisions
├── remote predicate node counts
├── terms value/batch counts
├── dynamic-filter counts
├── generated request/query characteristics
└── execution counters
```

### Scope

- [x] Translation/composition diagnostic events use stable structured reason codes, not ad-hoc log strings.
- [x] Remote Predicate IR -> Elasticsearch DSL diagnostics use the same model.
- [x] EXACT / PREFILTER / APPROXIMATE / residual counts.
- [x] `terms` values, batches, and request-byte estimates.
- [x] Array-membership and `any_match` pushdown counts.
- [x] Dynamic-filter values received/pushed/compacted/batched/rejected.
- [x] Remote requests, rows, bytes, pages, retries, cancellations, and failures where available.
- [x] Debug logging can render diagnostics without changing planner behavior.
- [x] Metrics/JMX consumers read the same counters/events.

### Release validation

Implementation commit `4ccc14f68d8de08deed7d1d196bf70dcee190b68` passes
`./mvnw -nsu -pl :trino-elasticsearch -Perrorprone-compiler clean verify`:
830 tests, zero failures/errors, 340 capability skips, both ES7/ES8 connector and
metadata suites, and plugin JAR/ZIP packaging. The artifact manifest identifies
the exact commit. Structured normalization and immutable snapshots, live JMX and
debug equivalence, actual HTTP retries, count responses, initial-scroll ownership,
failure cleanup, repeated close, no-scroll responses, and LIMIT completion all
have focused acceptance coverage. Commit history is consolidated to one tested
implementation commit; the earlier history remains on a backup branch.

GitHub run `34008876905` validates the identical merge tree. Its initial attempt
passed all connector, Maven, Error Prone, and artifact checks but timed out starting
the Hive cross-realm impersonation environment during Kerberos tool installation.
Attempt 2 passed all jobs on the same SHA, including the HDFS impersonation suite.
The phase implementation gate is complete. Documentation candidate
`8f97986301ae026de53c4246d0ec5a020a575186` additionally passes local
`./mvnw -nsu -pl :trino-elasticsearch,:trino-docs -Perrorprone-compiler clean verify`
with all 830 tests, documentation build, and packaging. Final release evidence is
tracked on PR #24 against its current head, not inferred from an earlier green SHA.
P1.4 and P2 were outside that historical P1.3 release; their current implementation
and local acceptance are tracked below.

### Architectural continuity

P1.4 search execution strategies and P2 aggregation/statistics paths must emit into this same diagnostic/accounting contract. They may add fields/counters but must not create replacement metrics pipelines.

---

## P1.4 — Search Execution Framework and Large-scan Optimization

**Status:** IMPLEMENTED — REVIEW FIXES AND LOCAL ACCEPTANCE COMPLETE

Implementation and measurements are recorded in [the execution audit](P1.4-P2-EXECUTION-DESIGN.md).
Checklist entries distinguish implementation, correctness tests, measurements,
and conditional decisions in the execution audit. Historical green gates do not
certify the review fixes. The final code passes clean verification with Error Prone,
AirStyle and both expanded benchmarks: 1,515 tests, zero failures/errors and 680
unsupported-capability skips. External CI/PR review is outside the current task
and is not claimed here. Default promotion of streaming remains explicitly rejected.

### Objective

Establish one permanent search-execution lifecycle and then optimize large scans by adding strategies and decoders behind it. Scroll is not a temporary phase implementation and PIT is not a replacement architecture.

### P1.4a — Stable search execution lifecycle

Define the long-lived contract used by every scan strategy:

```text
SearchExecutionStrategy
├── capability check
├── open query context
├── fetch next page
├── expose page/request accounting
├── cancellation
├── retry/failure classification
└── close query context
```

- [x] Adapt current Scroll execution to this contract without semantic changes.
- [x] Centralize clear-scroll/close behavior.
- [x] Centralize cancellation and failure cleanup.
- [x] Emit P1.3 diagnostics/accounting from the common lifecycle.
- [x] Preserve ES-version capability handling explicitly.

### P1.4b — Stable hit-decoding contract

Define one hit/page decoding interface consumed by all search strategies.

- [x] Existing JsonNode/materialized decoding works through the interface first.
- [x] Evaluate Jackson streaming decoding behind the same interface: implementation and equivalence tests delivered; benchmarks show workload-dependent benefit, so default promotion is rejected and the alternative remains opt-in (see execution audit).
- [x] Decoder selection must not change planner or search-strategy contracts.
- [x] Validate nested objects, arrays, NULL/missing, timestamps, binary, and raw JSON.

### P1.4c — PIT + `search_after` as an additional strategy

- [x] Benchmark Scroll through the common execution contract.
- [x] Implement PIT + `search_after` through the same contract where supported.
- [x] Benchmark throughput, heap, GC, request count, failure recovery, cancellation, and long-query stability.
- [x] Add capability/configuration-based selection policy.
- [x] Keep Scroll as a valid fallback strategy unless a future compatibility decision explicitly removes support; removing an implementation must not alter the execution contract.

### Acceptance criteria

- Planner and page-source code depend on the strategy/lifecycle interface, not a specific pagination mechanism.
- Changing strategy does not change SQL semantics or predicate planning.
- Cancellation closes all remote contexts.
- Accounting is comparable across Scroll and PIT.
- No optimization requires a later phase to replace the P1.4 execution abstraction.

Local measurement protocol: ES 7.17.27 and 8.11.3, 50,000 documents, three shards,
100-hit pages, three throughput rounds and a scan lasting at least 60 seconds
against a one-second keep-alive. Require exact ID coverage, zero duplicate IDs,
and zero remote open contexts after exhaustion, LIMIT, cancellation and injected
next-page failure. A new query must succeed after failure; transparent replay of
the failed snapshot remains forbidden. Report allocation bytes, heap-pool peak
upper bounds and GC counts/time separately, not as interchangeable memory metrics.
Decoder measurements use 100/1,000/10,000-hit pages, warm-up and both execution
orders. Workload-specific benefits do not authorize changing production defaults.

---

# P2 — Query-shape, Aggregation, and Statistics Hardening

**Status:** IMPLEMENTED — REVIEW FIXES AND LOCAL ACCEPTANCE COMPLETE

P2 extends the permanent P0/P1 planner and execution contracts. It does not introduce a second predicate model, diagnostics path, or scan lifecycle.

## P2.1 — LIMIT and TopN execution hardening

- [x] Review shard-aware LIMIT/TopN over-fetch correctness.
- [x] Express early termination through the P1.4 execution lifecycle.
- [x] Ensure remote predicate, sort, and limit state are preserved consistently in table handles.
- [x] Add cancellation as soon as the exact required row set is known.
- [x] Measure request/page/byte reduction through P1.3 accounting.
- [x] Keep fallback behavior exact when a remote TopN cannot be represented safely.

Exactness includes mapping semantics, not only Trino types: rounded `scaled_float`
doc values cannot implement ordering/grouping/numeric metrics on original `_source`
values. Regression coverage must assert fallback and compare SQL results.
Measure LIMIT and TopN against the same full scan: require three search/page
requests for shard-local N=10, fewer decoded source bytes, and the correct merged
global TopN. These byte counters describe decoded source, not compressed wire I/O.

## P2.2 — Aggregation execution hardening

- [x] Use the same Remote Predicate IR renderer for aggregation query filters.
- [x] Add common request/byte/page/resource accounting through P1.3 diagnostics.
- [x] Make composite aggregation page size configurable only if benchmarks justify it.
- [x] Centralize aggregation pagination/resource cleanup behind a stable aggregation execution contract if more than one execution mode is required; do not add an abstraction speculatively.
- [x] Preserve correctness restrictions for filtered, ordered, and exact DISTINCT aggregates.

## P2.3 — Statistics with Remote Predicate IR

Permanent policy:

```text
Can compute exact/useful statistics for current handle
    -> return them
Cannot prove statistics semantics or cost is unsafe
    -> return conservative unknown/empty statistics
```

The conservative fallback remains valid permanently. This phase extends the set of handles for which useful statistics can be produced.

- [x] Render supported exact Remote Predicate IR into statistics/count requests.
- [x] Never ignore a table handle's remote predicate.
- [x] Keep PREFILTER/APPROXIMATE statistics conservative unless semantics are explicitly defined.
- [x] Add request/document-count bounds.
- [x] Measure planning overhead before adding caches.
- [x] Add caching/selectivity improvements only through the same statistics contract.

The document threshold gates per-column aggregations, not the initial exact-count
work. Count, optional mapping lookup and optional column statistics are at most
three logical requests; transport timeouts are per request, not an end-to-end
planning deadline. Both mapping and statistics calls bypass backpressure retries;
search requests additionally carry an Elasticsearch query timeout. Test the
per-column branch, column limit, rounded mappings, timeout/partial-response and
mapping-failure fallbacks. Measure warmed row-only and per-column planning calls
(20 samples, median/p95, request counts and allocations) before considering cache
work. Cache, page-size configuration and a second aggregation strategy remain
explicitly not justified, rather than unimplemented mandatory features.

## P2.4 — Cross-feature invariants

- [x] Predicate + LIMIT.
- [x] Predicate + TopN.
- [x] Predicate + aggregation.
- [x] Predicate + statistics.
- [x] Dynamic filter + LIMIT/TopN where planner order permits.
- [x] Projection/handle rewrites preserve all remote state.
- [x] ES7/ES8 result equivalence and resource cleanup.

---

# P1.5 — Primitive Array UNSAFE Full-Text Pushdown

**Status:** COMPLETE — CI GREEN

Primitive `ARRAY(VARCHAR)` fields backed by analyzed Elasticsearch `text` mappings now reuse the
permanent Remote Predicate IR, `ElasticsearchPredicateTranslation`, composer, diagnostics, and
statistics contracts. Under `full_text_pushdown_mode=UNSAFE`, supported positive existential
element predicates are classified `APPROXIMATE` with no Trino residual when their Elasticsearch
translation is authoritative under the explicit UNSAFE contract. Exact keyword/numeric/timestamp
array behavior, SAFE/DISABLED behavior, same-element boundaries, and exact-only dynamic filtering
remain unchanged. Unsupported branches remain local, including partial OR and generic analyzed
lambda AND that cannot preserve same-element semantics.

Release evidence:

```text
BASE SHA:            44d719ac2977c98532234f3002376551997f00ac
IMPLEMENTATION SHA:  0b54aad215712f25eeb239901bd1356963b59e48
REVIEW BASELINE SHA: 125548b22070f2bd4dfadeb57f9e78a0ad45287f
PREVIOUS FINAL CODE SHA: 8713b1cdcad0e67ede9c0eb2d2730baa160d7503
PR:                  https://github.com/salingnh/trino/pull/25
PREVIOUS CI RUN:     34684378551 (green on PREVIOUS FINAL CODE SHA)
PREVIOUS CHECK SUITE: 93953453750 (91/91 checks successful)
```

The final validation record, including review-fix resource ownership, ES7/ES8 results, serial
aggregate counts, PIT 404 baseline comparison, exact-SHA CI, and independent review, is in
`UNSAFE-ARRAY-PUSHDOWN-PLAN.md`. The final branch head after this documentation-only closure is
validated separately by the exact-SHA CI recorded in PR #25 and the completion report.

Corrective resource-admission closure:

```text
RESOURCE CORRECTION CODE SHA: 7850ed4acd62ad2eb1ff454aff4a1793a93da0b5
CI RUN:              34705217944 (success on CORRECTIVE CODE SHA)
CHECK SUITE:         94006115070 (94/94 GitHub Actions checks successful)
```

The corrective hardening adds one authoritative tree-wide resource calculation to the permanent
predicate composer: total rendered query leaves, independent `Terms` value counting, rendered
boolean depth, and rendered request bytes. Over-budget static, full-text, and final metadata
compositions remain local; dynamic-filter rejection remains exact-only, fail-open, and diagnostic
`REJECTED`. No new SQL pushdown capability or P1.5 semantic boundary was introduced. The exact
documentation-bearing PR head and its CI result are recorded in the final completion report and
PR #25 after this evidence update is pushed.

Domain-review correction (2026-09-13):

```text
REVIEW BASE SHA:     f0899ab7a95ebd419d2d7fdb206d875ab460a009
FINAL CODE SHA:      e6cd6732f5724e06feb98fe8719a00893d210dbf
```

Whole-array discrete domains remain local; only scalar VARCHAR domains can enter the analyzed
scalar translator. Scalar UNSAFE `starts_with` now consumes its matching synthetic prefix range,
so a local lexical range cannot discard an admitted analyzer match. Independent ranges,
SAFE/DISABLED behavior, resource fallback, and ARRAY same-element scope remain unchanged.
RED/GREEN SQL-planner evidence for ES7/ES8 and final validation are recorded in
`UNSAFE-ARRAY-PUSHDOWN-PLAN.md` under "Domain review corrections". Earlier CI entries above refer
to earlier source SHAs; the exact updated PR head and CI result are recorded in PR #25.

# P3 — Optional SPI Extensions

**Status:** RESEARCH DISPOSITION RECORDED — NO PRODUCTION PUSHDOWN

The [execution audit](P1.4-P2-EXECUTION-DESIGN.md#p3-disposition) records why sample
and generic join pushdown remain disabled. These were optional research items,
not commitments to enable unproven SQL semantics.

## `applySample`

Research only after P0/P1/P2. Elasticsearch sampling semantics must be proven against Trino TABLESAMPLE semantics before any production pushdown is added. If implemented, it must extend the existing table-handle/query-shape and execution contracts rather than creating a side execution path.

## `applyJoin`

Do not prioritize generic join pushdown. Preferred architecture remains:

```text
Trino join
  -> build-side dynamic filter
  -> DynamicFilterPlanner
  -> exact Term/Terms/Range Remote Predicate IR
  -> SearchExecutionStrategy
  -> Elasticsearch
```

A future join-pushdown proposal must first demonstrate that it can reuse the permanent predicate, diagnostics, and execution contracts without replacing them.

---

# Current execution order

```text
P0 COMPLETE / GREEN
  │
  ▼
P1.1 any_match COMPLETE / MERGED
  │
  ▼
P1.2 Predicate Composition + Translation Contract   <- COMPLETE / MERGED / GREEN
  │
  ▼
PRODUCTION-STABLE BASELINE                          <- P0 + P1.1 + P1.2 + TEST HARDENING
  │
  ▼
P1.3 Permanent Diagnostics / Observability          <- COMPLETE / GREEN
  │
  ▼
P1.4 Stable Search Execution Framework              <- IMPLEMENTED / LOCAL ACCEPTANCE COMPLETE
  │       ├── Scroll strategy
  │       ├── stable decoder contract
  │       └── PIT + search_after strategy after benchmarks
  ▼
P2 Query-shape / Aggregation / Statistics Hardening  <- IMPLEMENTED / LOCAL ACCEPTANCE COMPLETE
  │
  ▼
P3 Optional SPI Extensions
```

## Phase-start checklist

Before coding any future phase, record answers to all of the following in the branch/PR description or roadmap update:

- [ ] Which permanent abstractions does this phase use?
- [ ] Does it introduce a new permanent abstraction? Why is the current architecture insufficient?
- [ ] How do all currently known later phases extend this abstraction without replacing it?
- [ ] Is any code being introduced with a known removal/replacement phase? If yes, redesign before implementation.
- [ ] Are compatibility bridges isolated from new functionality?
- [ ] Are exactness, residual, NULL/missing, multi-valued-field, cancellation, and resource-lifecycle semantics defined?
- [ ] What focused, connector, ES8/ES9, and CI gates prove completion?

Update this file after every completed stage, including the exact tests/CI used to validate completion.
