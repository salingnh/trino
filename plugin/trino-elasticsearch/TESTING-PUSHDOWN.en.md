# Elasticsearch Pushdown Testing and Results

[Read the Vietnamese version](TESTING-PUSHDOWN.vi.md)

**Updated on 2026-12-05.**

The active acceptance matrix is Elasticsearch 8.11.3 and 9.5.6. Elasticsearch 7 suites
are excluded from this gate. Existing historical ES7 reports are not current gates.

Run expression acceptance against fresh containers, covering SCROLL and PIT:

```bash
./mvnw -pl :trino-elasticsearch \
  -Dtest=TestElasticsearch8ExpressionPushdown,TestElasticsearch9ExpressionPushdown,TestElasticsearch8PointInTimeExpressionPushdown,TestElasticsearch9PointInTimeExpressionPushdown test
```

For an existing test cluster, set `-Dtesting.elasticsearch8.url=http://host:port`
and/or `-Dtesting.elasticsearch9.url=http://host:port`. Each expression suite owns
and deletes only its randomly named `expression_pushdown_*` index. External
clusters must be dedicated to testing. Metadata suites that assume an empty
cluster still require isolated containers.

For an opt-in benchmark, run the expression suites with
`-Dtesting.elasticsearch.expression.benchmark=true` and
`-Dtesting.elasticsearch.expression.benchmark-rows=10000`. The benchmark creates
its own documents, verifies result equality across local/native-only/scripted
modes, warms each mode, interleaves three measured runs, and logs min/median/max
wall time. It measures end-to-end query latency, not isolated Elasticsearch CPU.

The connector regression command excludes ES7 explicitly:

```bash
./mvnw -pl :trino-elasticsearch '-Dtest=Test*,!TestElasticsearch7*' test
```

## Planner and projection CI regression coverage 2026-12-05

The ES8/ES9 workflow now runs `TestConnectorExpressionTranslator`,
`TestPartialTranslator`, `TestPushPredicateIntoTableScan`, and
`TestPushProjectionIntoTableScan`. All **61 planner tests passed locally**.
The tests cover complete LET translation, preservation of local bindings, and
partial extraction when a complete expression cannot be translated.

The Elasticsearch projection-plan regression checks scalar-script pushdown both
enabled and disabled. With scripts enabled, it requires the arithmetic script
to remain a prefilter and the SQL filter to remain in Trino. With scripts
disabled, only the native equality predicate is pushed down. The complete
projection-plan test passed against ES8.11.3 and ES9.5.6 through the external
test-cluster URL override, including both scalar-script settings on each backend.

## ES7 prefix compatibility correction 2026-12-04

A targeted compatibility run used a temporary Elasticsearch 7.17.29 container,
as requested, alongside ES8.11.3 and ES9.5.6. The regular acceptance gate remains
ES8/ES9.

For an explicitly mapped keyword with `index:false, doc_values:true`, ES7 rejects
native prefix queries and the range inferred by Trino from `starts_with`.
The connector now records backend support for doc-values pattern queries and
keeps unsupported native predicates in Trino. ES8/ES9 retain native prefix
pushdown. If the backend capability cannot be established, the connector uses
the conservative local path. Existing indexed keyword predicates retain their
native execution.

- **5/5 targeted integration tests passed**, covering ES7 SCROLL and ES8/ES9
  SCROLL/PIT. Each compares pushdown on/off with scripts enabled and disabled,
  indexed and doc-values-only keywords, NULL/missing values, and empty/ASCII/
  Unicode prefixes. Plans confirm the ES7 local filter and ES8/ES9 pushdown.
- **59/59 related unit tests passed**, including scalar translation, mapping
  safety, schema merging across indices, and metadata JSON compatibility.
- Compilation and Airstyle passed. A direct native prefix request reproduced
  HTTP 400 on ES7 before checking connector behavior.

The temporary ES7 test class was kept outside the repository. Its container,
anonymous volume and downloaded image were removed after the test. Test indices
were cleaned on all three backends. This run covers the prefix compatibility
correction. Full module regression and remote CI were outside this run.

## Review corrections and revalidation 2026-12-03

This validation applies to `Feat/elasticsearch-expression-pushdown` after the six
review corrections. Elasticsearch 8.11.3 and 9.5.6 were reached through an SSH
tunnel to the existing lab instances. Each expression suite used a random index
and compared query results with `allow_pushdown_into_connectors=false`.

| Correction | Regression coverage |
| --- | --- |
| TRY with AND/OR | A failing first operand reaches TRY before a later operand can determine the result. Both operand orders are covered. |
| Strict argument evaluation | A NULL argument stops evaluation before a later division by zero. Bitwise, arithmetic, math/logarithms, casts, string operations and comparisons are covered. |
| Chained regex ranges | `[a-c-x]` and `[^a-c-x]` stay in Trino. The fixture includes a hyphen to detect false negatives. |
| Temporal formatting | `date_format` and `format_datetime` round microseconds to milliseconds at midnight and before the epoch. |
| Time-zone offsets | `parse_datetime` with `+1500` retains the Trino error even when an ES comparison would otherwise exclude the row. |
| Index-level ignore_above | Keyword projection and predicates retain source values omitted from doc values. The index-level setting is exercised on ES9. |

The expanded regression group passed **152/152 tests**. This includes expression
translation, scalar/array predicates, composition, mapping safety, query-shape
handles and projection plans. The preceding acceptance run passed **32 tests**
with four optional benchmark tests skipped. A separate **4/4 plan checks**
confirmed that the affected TRY predicates execute through pushdown on both
backends and pagination strategies.

The follow-up acceptance run added 17 NULL/error-order predicates across the
function families to the four expression suites. It passed **40/40 tests** with
four optional benchmark tests skipped, zero failures and zero aborted tests.
These 40 tests include the four TRY plan checks. The added expressions cover
`bitwise_and`, `bitwise_or`, `bitwise_xor`, `bit_count`, `bitwise_left_shift`,
integral/floating arithmetic, `pow`, `log`, `sin`, `TRY_CAST`, `concat`, `length`,
`strpos`, `substr`, `starts_with` and comparison inside CASE. Equivalence checks
cover supported remote execution and expressions that retain Trino evaluation.

Compilation and Airstyle passed. Test indices were cleaned after both acceptance
runs. The full module and GitHub CI were outside this focused revalidation.
The performance matrix published on 2026-11-26 precedes these corrections.

```bash
./mvnw -pl :trino-elasticsearch \
  -Dtesting.elasticsearch8.url=http://localhost:29221 \
  -Dtesting.elasticsearch9.url=http://localhost:29223 \
  -Dtest=TestElasticsearch8ExpressionPushdown,TestElasticsearch8PointInTimeExpressionPushdown,TestElasticsearch9ExpressionPushdown,TestElasticsearch9PointInTimeExpressionPushdown test
./mvnw -pl :trino-elasticsearch airstyle:check
```

## Expression expansion validation: 2026-11-26

The audited inventory contains 64 concrete test classes. Four ES7 classes are
excluded; the active inventory contains 60 classes. Units and expression
acceptance run together, while connector/metadata/null-value/PIT suites use
isolated test clusters with one class at a time and a clean index namespace
between classes. ES8 runs with one test worker; the parallel ES9 connector suites
use two workers. Metadata suites retain SAME_THREAD execution. The complex-type
fixture uses the isolated ES8 cluster. Optional benchmarks remain opt-in.

Full connector regression uses temporary containers capped at 4 GB RAM and two
CPUs, with `ES_JAVA_OPTS=-Xms1g -Xmx1g -XX:ActiveProcessorCount=2`. An initial ES8
attempt capped at 2 GB was killed by the container's memory cgroup; all 71 failed
cases from that interrupted attempt reported closed connections. The interrupted
connector suite was rerun on the final configuration.

Local evidence for this branch:

- `TestConnectorExpressionTranslator,TestPushPredicateIntoTableScan`: 47 tests,
  zero failures/errors. This includes deterministic TRY pushdown and retention of
  non-deterministic bodies in the engine.
- Connector units, projection plans and ES8/ES9 expression acceptance under
  SCROLL/PIT: 395 tests, zero failures/errors, five optional benchmark skips.
  Both exact-plan assertions and pushdown-on/off result comparisons pass.
- `verify -DskipTests -Pci` passes for SPI, planner and connector. Clean
  `test-compile -Dair.check.skip-all=true -Perrorprone-compiler` passes for planner
  and connector; the final projection-collision guard and tests are also compiled
  with Error Prone and pass the connector CI checks.

The final isolated backend runs all pass with zero failures/errors:

| Suite | Elasticsearch 8.11.3 | Elasticsearch 9.5.6 |
| --- | --- | --- |
| Metadata | 9 tests | 9 tests |
| Null-value semantics | 2 tests | 2 tests |
| Connector with SCROLL | 348 tests, 174 capability skips | 348 tests, 174 capability skips |
| Connector with PIT/streaming | 348 tests, 174 capability skips | 348 tests, 174 capability skips |

The isolated complex-type fixture passes four tests. The existing search-execution
benchmark is selected but skipped by its opt-in condition. Together with the
focused run, these cover all 60 active connector test classes. ES7 is not run.

### Ten-million-document scaling run

The ES8/ES9 scaling run for the expanded functions uses an indexed 1% branch
and representative full-scan controls. Separate reports describe the three
scaling axes, exact artifact provenance, correctness checks, and measured limits:
[English performance report](../../testing/elasticsearch-query-shape-lab/EXPRESSION-SCALING-20261126.en.md).

The scaling preflight found that builtin `date_parse` returns `timestamp(3)`;
the translator now preserves units for both timestamp(3) and timestamp(6).
The focused suite after that fix reports **396 tests: 391 passed, five optional
benchmark skips, zero failures/errors**. Connector CI checks, Error Prone and
Airstyle pass for the measured artifact. The earlier full regression and 10,000-row
benchmark below were run before this precision fix.

### Expression benchmark

All four opt-in benchmark tests pass on ES8/ES9 under SCROLL/PIT. Each suite adds
10,000 benchmark documents alongside its correctness fixtures, checks equality
in all three modes, warms each mode twice and interleaves three measured runs.
The table reports median end-to-end query wall time in milliseconds. The
scripted mode permits scripts and computed projections while retaining native
predicate preference; it does not force native predicates into scripts.

| Strategy | Query | ES8 local/native/scripted (ms) | ES9 local/native/scripted (ms) |
| --- | --- | --- | --- |
| SCROLL | Native range | 281 / 26 / 23 | 257 / 35 / 30 |
| SCROLL | sin filter | 290 / 283 / 68 | 262 / 264 / 74 |
| SCROLL | Prefix + sin | 285 / 282 / 75 | 282 / 294 / 93 |
| SCROLL | Bitwise filter | 260 / 293 / 67 | 250 / 254 / 75 |
| SCROLL | Projection | 286 / 267 / 335 | 308 / 294 / 381 |
| PIT | Native range | 353 / 58 / 60 | 251 / 23 / 23 |
| PIT | sin filter | 338 / 329 / 88 | 252 / 249 / 65 |
| PIT | Prefix + sin | 328 / 311 / 86 | 260 / 284 / 67 |
| PIT | Bitwise filter | 296 / 348 / 78 | 253 / 249 / 69 |
| PIT | Projection | 316 / 309 / 820 | 271 / 244 / 794 |

The native-range case counts `n > 5000`; the other filter cases count matches of
`sin(d) > 0`, prefix plus sin, or `bitwise_and(n, 1) = 1`. The projection case
sums a CASE expression over sin. Script predicates reduce latency on these
filter workloads, while runtime projection is slower on this fixture. Script
pushdown remains opt-in; these shared-host end-to-end timings are workload
evidence rather than an Elasticsearch CPU benchmark or a general speedup claim.

The dedicated `elasticsearch-expression-pushdown.yml` workflow runs planner tests
and the connector gate in an ES8/ES9 matrix with fresh containers. A local check
does not substitute for a green remote CI run.

This document defines the mandatory test protocol for any Elasticsearch connector change that alters planner, predicate IR, table-handle state, execution lifecycle, or another architectural boundary.

A green test suite is not sufficient when the architecture changed. Existing tests must be re-audited to ensure they still validate production semantics rather than an obsolete implementation.

## Mandatory rule

When a change modifies an architectural contract, the phase owner must perform all of the following before the phase can be marked complete:

1. Inventory the entire `plugin/trino-elasticsearch` test suite, not only tests changed by the PR.
2. Identify every test that touches the changed architectural boundary directly or indirectly.
3. Classify each affected test as one of:
   - **semantic contract** — validates SQL/Elasticsearch correctness and remains valid;
   - **current architecture** — validates a permanent production abstraction and remains valid;
   - **compatibility boundary** — validates a production compatibility path that still executes;
   - **obsolete implementation** — validates a retired representation/path and must be removed or rewritten.
4. Never update an expected value merely to make an obsolete test pass. First decide whether the behavior represented by the test is still a production contract.
5. Remove tests for dead compatibility helpers and retired intermediate representations. Replace them with tests at the permanent abstraction that owns the behavior now.
6. Re-run the complete connector test suite after the audit, including both Elasticsearch 8 and Elasticsearch 9 integration suites.
7. Review test coverage after execution. A passing suite that no longer exercises a migrated behavior is a regression in test quality.

## Pushdown correctness invariants

These invariants apply to every architecture phase and are stronger than a simple “keep a residual” rule.

### Remote candidate must be lossless

A Trino residual can eliminate false positives returned by Elasticsearch. It cannot recover a row that an Elasticsearch pre-filter already removed.

Therefore:

```text
PREFILTER
  => remote predicate may be a superset of SQL matches
  => remote predicate MUST NOT introduce false negatives
  => Trino residual remains authoritative

APPROXIMATE
  => false positives and/or false negatives may exist
  => allowed only under explicit UNSAFE semantics
```

The presence of a residual never makes a lossy remote predicate safe. Analyzer-dependent text transformations, stop-word removal, stemming, case folding, ASCII folding, tokenization, or other index-time rewriting require an explicit no-false-negative proof before they can be used as PREFILTER candidates.

### Planner ownership cannot be bypassed by compatibility code

`remaining` and `residual` are different architectural outcomes:

```text
remaining
  => planner does not own the subtree
  => compatibility boundary may inspect/translate it

residual
  => planner owns the subtree and deliberately keeps Trino authoritative
  => compatibility boundary MUST NOT retry or reinterpret it
```

Partial OR, unproven NOT, resource-budget rejection, and recognized full-text forms deliberately rejected by SAFE are planner-owned residuals. A legacy path must never get a second chance to push a predicate that the permanent planner rejected for correctness.

### Document scope must not be collapsed into same-value scope

Elasticsearch multi-valued fields do not preserve the distinction between a Trino scalar column and a remotely multi-valued field strongly enough for a global IR normalizer to assume one-value semantics.

For example, a document with values `[5, 25]` satisfies these independent document-scope predicates:

```text
Range(field > 10)
AND
Range(field < 20)
```

because different values may satisfy each clause. Rewriting them globally to `Range(10 < field < 20)` would create a false negative.

Therefore the global Remote Predicate IR normalizer may flatten and deduplicate boolean structure, but it must not fuse independent ranges merely because they use the same field name. Range fusion is allowed only at an abstraction that has explicit same-value proof, such as the `any_match` lambda translator after it proves both bounds apply to the same array element.

## Required coverage layers

Architecture-changing PRs must cover all applicable layers:

### 1. Translation/IR unit tests

Validate:

- translation outcome and reason;
- EXACT/PREFILTER/APPROXIMATE enforcement;
- `remaining` versus planner-owned `residual`;
- IR normalization without semantic changes;
- serialization/round-trip where table-handle state is involved.

### 2. Planner/composer tests

Validate:

- complete and partial AND;
- complete and partial OR;
- EXACT/PREFILTER/APPROXIMATE composition matrix;
- residual retention/removal;
- repeated `applyFilter` fixed points;
- existing remote predicate composition;
- document-scope versus same-element array semantics;
- independent same-field ranges are not fused without same-value proof;
- resource-budget fallback;
- unsupported NOT behavior until NULL/missing equivalence is proven;
- rejected planner-owned predicates cannot fall back through legacy metadata.

### 3. Metadata boundary tests

`TestRuleBasedElasticsearchMetadata` tests only runtime orchestration and compatibility boundaries that are still reachable in production.

Predicate recognition or retired synthetic-domain lowering must not be tested here merely because this class historically contained that implementation.

### 4. DSL rendering tests

Validate the generated Elasticsearch query structure for composed IR, including deterministic bool trees, `terms` batching, ranges, full-text predicates, and enforcement wrappers.

### 5. Elasticsearch 8 and 9 acceptance tests

Every architecture migration affecting remote predicates must execute against both supported Elasticsearch generations and compare SQL results with Trino semantics.

Required regression families include:

- scalar equality/range/LIKE/regexp;
- keyword and analyzed-text behavior;
- analyzers that rewrite source text, specifically to detect false-negative PREFILTER behavior;
- same-field and cross-field conjunctions;
- exact and proven-prefilter OR;
- mixed translatable/untranslatable OR;
- primitive-array membership;
- `any_match` same-element constraints;
- NULL, missing field, empty array, and source-array NULL elements;
- case-preserving remote field names;
- large `IN`/`Terms` and request-budget fallbacks;
- dynamic filters;
- limit/aggregation handle preservation where remote predicate state is present.

## P1.2 audit decisions

P1.2 changes the predicate translation/composition architecture. The following audit decisions therefore apply:

- `ElasticsearchPredicateTranslation` and `ElasticsearchPredicateComposer` are the primary semantic test targets.
- Partial OR, unproven NOT, resource rejection, and recognized but unproven SAFE full-text translations are planner-owned residuals. Tests must not expect them to return through the legacy compatibility boundary.
- SAFE analyzed-text equality/LIKE is not remotely prefiltered without a no-false-negative proof. UNSAFE remains the explicit approximation boundary.
- `ElasticsearchRemotePredicateNormalizer` performs deterministic semantic normalization only: flattening, deduplication, and recursive normalization. It does not fuse independent same-field ranges because document-scope predicates may be satisfied by different remote values.
- Same-value range fusion remains encapsulated in translators that can prove that semantic scope, including the existing `any_match` translator.
- Contradictory independent ranges are not encoded using a temporary fake match-none expression. They remain valid independent clauses until a permanent IR representation and same-value proof justify a stronger rewrite.
- `TestRuleBasedElasticsearchMetadata` is restricted to facade/runtime fixed-point, residual orchestration, and compatibility-bypass regression tests.
- Historical tests for synthetic `TupleDomain` full-text lowering are obsolete once runtime lowering targets Remote Predicate IR directly; those tests and their test-only production helper must not be preserved as architectural requirements.
- P0 and P1.1 acceptance tests remain mandatory regression inputs and are inherited by the P1.2 Elasticsearch 8/9 suites.

## Completion commands

Focused tests may be used during implementation, but the final architecture gate always includes the full module:

```bash
./mvnw -pl :trino-elasticsearch -Dtest=<affected-test-class> test
./mvnw -pl :trino-elasticsearch airstyle:check
./mvnw -pl :trino-elasticsearch '-Dtest=Test*,!TestElasticsearch7*' test
```

The GitHub CI matrix must then complete successfully. Connector test failures, compile failures, AirStyle failures, Error Prone failures, Elasticsearch 8 failures, and Elasticsearch 9 failures are analyzed independently by root cause.

## Phase completion evidence

An architecture-changing phase is complete only when the PR records:

- which permanent contracts changed;
- which existing test classes were audited;
- which obsolete tests were removed or rewritten and why;
- which new tests replaced their semantic coverage;
- full connector test result;
- Elasticsearch 8 result;
- Elasticsearch 9 result;
- confirmation that the next roadmap phase can consume the architecture without replacing it.
