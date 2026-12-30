# Multi-room replay: driving a site from recorded observations

A site can be advanced in two ways. Without a plan it generates its own inputs, which is what every
run did before datasets existed and what the companion UI still does. With a **replay plan** each
room is told where its server inputs come from: a normalised customer workbook, or the same seeded
generators as before. The two can be mixed in one run, room by room.

This document owns the multi-room replay topic. Three neighbouring topics live elsewhere and are
not restated here:

- the workbook format, its rules and the **single-room** electrical replay session:
  [Customer datasets](customer-datasets.md);
- the history windows, the queries and the **output archive** on disk:
  [Multi-room site history](site-history.md);
- the five targeted orders and how an order relates to an advance:
  [Targeted operations](site-operations.md).

Everything the plan adds is internal to `com.cpz.sim.datacenter.factory`. No public type, method or
file format is introduced, and the external format of a plan is deliberately left unfixed.

## The plan

A plan is a value. It carries one common grid and one source per room, and nothing else: no model,
no session, no engine, no live collection and no open file.

```java
SiteDatasetPlan plan = SiteDatasetPlan.of(
        Instant.parse("2026-12-01T00:00:00Z"),   // S, the first instant every room is asked for
        12,                                      // N, from 1 to SiteDatasetPlan.MAX_POINTS
        Duration.ofSeconds(1),                   // Δ, the step the whole site advances with
        List.of(
                new SiteDatasetPlan.RoomEntry(new RoomCode("ROOM-01"),
                        new ReplayRoomSource(
                                DatacenterDataInputMode.UTILIZATION_DRIVEN,
                                Path.of("ROOM-01.xlsx"),
                                new RoomDatasetBinding("MS08-ROOM-01", "CPZ-MS08", "v1", "P01"),
                                Duration.ofSeconds(3))),
                new SiteDatasetPlan.RoomEntry(new RoomCode("ROOM-02"),
                        new SyntheticRoomSource(
                                DatacenterDataInputMode.POWER_DRIVEN))));

DatacenterSiteCoordinator site =
        new DatacenterSiteCoordinator(declaration, Duration.ofSeconds(1), seedPolicy, plan);
```

The grid is the run's decision, never the data's: for `k` from `1` to `N` the instant asked for is
`S + (k-1)·Δ`, and `Δ` is not adjusted to whatever nominal sampling interval a workbook happens to
declare. `Δ` must be the same duration the rooms advance with; a plan whose step differs from the
site's `timeStep` is refused, because `S`, `Δ` and the engine's `k·Δ` describe one clock.

A plan is built from an **ordered list**, not from a map, so a room named twice is refused with both
positions rather than silently replaced. Room codes are compared exactly as written: case and
admitted whitespace are part of the code, here as everywhere a `RoomCode` is used.

### The two kinds of source

`RoomDatasetSource` is a sealed pair, and the kind is **declared**, never deduced from whether a
file happens to exist. A plan that names a missing workbook is a run with a missing file, not a run
that quietly falls back to the generator.

| | admits | what it needs |
| --- | --- | --- |
| `SyntheticRoomSource(mode)` | all three modes | nothing; the seeded generators are built as always |
| `ReplayRoomSource(mode, workbook, binding, maximumHold)` | `UTILIZATION_DRIVEN`, `POWER_DRIVEN` | one normalised `0.1-proposed` workbook per room |

The two are **top-level** types rather than records nested in `RoomDatasetSource`, and the reason
is the one D14 cares about: a record nested in an interface is implicitly `public`, so writing them
that way would have added two public types to the published surface. As top-level types in the same
package they stay package-private and the surface does not move.

Replay is replay of `ServerSamples` and of nothing else. `TEMPERATURE_DRIVEN` is refused when the
source is written, and rack-level power replay is refused too: a `POWER_DRIVEN` replay over a room
whose `powerInputGranularity` is `RACK` is rejected, naming both values, rather than being handed a
`SERVER` granularity it never declared.

### The effective mode

The mode a source carries is the one the room actually runs with, and it may differ from the one
the room's JSON declares. The declaration is never modified: `SiteDatasetPlan.effectiveSite(...)`
returns a copy of the site in which each room carries its effective mode and **only** that. Both
granularities stay exactly as the room declares them.

### The declared link

`RoomDatasetBinding` is what the operator states the workbook must carry — its `datasetId`, its
`configurationId`, its `configurationVersion` and optionally its `partId` — written down before the
file is opened. Reading an identity out of a workbook and then comparing it with itself would check
nothing, so nothing in a binding is ever filled in from the file it validates.

## Preparing a run

Building a replaying coordinator does the whole preparation, in order, **before** the object
exists. If any part of it fails there is no coordinator at all.

1. **Effective declaration.** The plan and the site must name exactly the same rooms, and every
   effective mode must be one its room can run.
2. **Models.** The site is built once, and the same models are used for checking the observations
   and for running the rooms.
3. **Import.** Every workbook the plan names is read, linked, validated and checked for the metric
   its mode replays. Every replayed room is examined, so a run with problems in two rooms is told
   about both at once, in a `SiteDatasetImportException` carrying every diagnostic.
4. **Assembly.** One session per room, with one model, one clock, one engine and the complete
   productive composition. A replayed room is not a different kind of session, and no second engine
   is created anywhere.
5. **Coverage.** Every point of the grid is required to be answerable by every installed server of
   every replayed room, including the ones installed `OFFLINE`. The first instant that cannot be
   answered throws a `SiteDatasetAvailabilityException` naming the room, the server, the point, the
   instant, the metric, the dataset and its retention.

Nothing is read from disk after that. The observations are values, so the workbooks may be moved or
deleted and a `restart()` still rebuilds the same run.

### The four import phases

A diagnostic says which of four different questions it answers, because the answer to one says
nothing about the others:

| phase | question |
| --- | --- |
| `READ` | can these bytes be opened and parsed as a `0.1-proposed` workbook? |
| `LINK` | is this the workbook the run said it would be? |
| `VALIDATION` | do the dataset's own rules hold, against the declared link and the installed room? |
| `METRIC` | does every server sample carry the field this room's mode replays? |

Warnings stop a run exactly as errors do: a sample whose quality is not `VALID`, or whose
provenance is unresolved, is not an approved observation.

The digest recorded for a workbook is the digest of the bytes that were parsed, and it cannot be
anything else. A file is read **once**, into a private capture; that capture is digested; and that
same capture is what gets parsed. From the moment the bytes are in hand the file on disk takes no
further part in the import.

Comparing two readings would not have been enough. A file that holds A, becomes B while the import
works, and is put back to A before anyone looks again is indistinguishable from a file that never
changed, and a parse in the middle of that window reads B. So there is no second reading to
compare: there is one reading, and everything comes from it.

The loader takes a path, so the capture is handed to it as a private temporary copy of itself -
created with the restrictive permissions the platform gives a temporary file, read once, and
deleted whether the parse succeeded or failed. That copy is never observable: every diagnostic,
every import and the archived run configuration name the **logical** workbook the run declared.
The original workbook is never written, moved or copied over.

### Selection

One observation answers one instant: the latest sample at or before it whose age is **strictly**
below that room's `maximumHold`, and which is inside the coverage the dataset declares. There is no
interpolation, no wrapping, no repetition of cycles and no implicit zero. Retention is per room, so
two rooms sampled at different cadences are asked the same instants and answer from their own
series. A query that lands exactly on a sample selects that sample.

## Advancing, and the end

`step()` advances the whole site one tick, as it always did. A replaying run adds one barrier: after
the archive check and the room-clock check, and **before the first engine of the tick**, every
replayed room is asked whether it can answer that tick's instant. All of them are asked before any
of them runs, so an unusable observation in the last room stops the first room from advancing. The
check selects and discards, so it consumes no generated source, moves no generator and touches no
clock; a failure of it is reported with the phase `DATASET_PRECHECK` and with no room advanced.

After `N` confirmations the run is finished. `planCompleted()` says so, and `step()` refuses with an
`IllegalStateException` thrown **before anything is touched**: the state stays `ACTIVE`, the
published tick and snapshot stay exactly as the last confirmation left them, no diagnosis is
written, and asking again changes nothing again. Reading — a snapshot, a history page, a trace —
never advances anything either.

**A finished run refuses targeted orders too.** An order becomes visible in the next confirmed
tick and never earlier, and a finished run has no next tick, so carrying one out would leave the
entity in a state no capture ever recorded and no query can report. All five orders are therefore
refused, before the room or the entity is looked up, with the reason the other guards already use —
see [Targeted operations](site-operations.md#errors-refused-or-failed-after-it-began). Nothing else
is blocked: queries, `close()`, `retryArchive()` and `restart()` all go on working, and a restart
opens a run that accepts orders again. A site with no plan is never finished, so none of this
applies to the purely generated route.

The three states of a site are unchanged: `READY`, `ACTIVE`, `FAILED`. An invalid preparation
produces no site, a failed advance leaves the site `FAILED` with its last confirmed pair intact, and
a finished run is simply an `ACTIVE` site that will not advance again.

## Restart

`restart()` rebuilds every session from the definition, the step, the seed policy and the
observations already in memory. No workbook is reopened, no seed changes, and the previous sessions
are dropped rather than reset: a powered-off server, a disabled cooling unit and any other
intervention do not survive, and orders are not replayed. The whole grid is required to be coverable
again before the rebuilt sessions are adopted. The site is left at the origin with no snapshot and
an empty history under a **new run identity**, and the first advance afterwards confirms tick `1`
and asks for `S` again.

## Traceability

For a confirmed tick, a site can say what one server was observed to be, what it was actually given
and what the simulation made of it — three different things, kept apart:

```java
SiteDatasetTrace trace = site.trace(room, server, tickIndex).orElseThrow();
trace.observation();      // the source row, whole and unmodified
trace.requestedUtc();     // the instant the grid named
trace.sourceUtc();        // the instant of the observation that answered it
trace.age();              // how long it had been held
trace.provenance();       // what the workbook declared
trace.consumed();         // the value that reached the model, or EMPTY when it was not taken
trace.resultUtilizationFraction();
trace.resultPowerWatts(); // what the room ended the tick with
```

An **eligible** input is not a **consumed** one. An installed server that is offline keeps its
observation and consumes nothing: `consumed()` is empty and the result is zero. A consumed input is
not a result either: the rest of the composition runs afterwards, and the recorded power of a row is
not the power the model computes from its recorded utilization.

A trace is derived on demand from the imported observations and from the snapshot the tick
published, so no series is duplicated into a snapshot or a history. It is empty when there is
nothing to answer with: before the first advance, for a tick an attempt failed on, for a tick whose
whole snapshot has already left the history's full window, and for a room or a server the run does
not have.

## What a replaying run writes down

The run configuration beside the durable history — see
[the archive](site-history.md#how-the-run-was-set-up) — records three things, kept apart on
purpose. It is at version `3`.

**The declaration, as it was given.** `site` is the configuration the run received, mode included:
a room that declares `UTILIZATION_DRIVEN` and is run as `POWER_DRIVEN` is written here declaring
`UTILIZATION_DRIVEN`. Handing that member back to `JsonDatacenterConfigLoader.loadSite` recovers
the site that was asked for.

**What actually ran.** `effectiveModes` carries, for **every** room of the site and not only the
replayed ones, the mode it declares and the mode it ran with. The two are recorded separately
because neither can be derived from the other: the final modes do not contain the declaration, and
the declaration does not say what was substituted.

**Which datasets drove it.** `replay` carries the grid and, per replayed room, the effective mode,
the retention, the SHA-256 of the bytes that were imported and the dataset's identity —
`datasetId`, `configurationId`, `configurationVersion` and `partId`. That identity is the
**validated** one, the one the workbook itself carried. Where the run declared a value the two are
the same string, because validation refused anything else; where the run declared nothing, as with
an unstated `partId`, the value the workbook carried is what gets recorded, so a run never loses
the part it actually read.

It carries **no observation and no path**: a path is a private detail of the machine that ran it,
and a digest identifies a file without disclosing where it lived. A run that replays nothing writes
no `replay` block at all.

Older documents are still read and are not embellished. Version `1` had no `replay` block and no
`effectiveModes`; version `2` had `replay` but no `effectiveModes`, and recorded the *effective*
declaration under `site`. Reading either back yields exactly what it holds — `effectiveModes()` is
empty for both — rather than a value reconstructed from something else.

## Limits

- One workbook per room, named explicitly. Workbooks are never discovered by scanning a directory
  and never unified into one file.
- `ServerSamples` only. Rack, room and cooling observations are imported and preserved, and nothing
  reads them as inputs.
- `N` is bounded by `SiteDatasetPlan.MAX_POINTS` (1000), the step and the retention must be
  positive, and the whole range is checked for representability before anything is accepted.
- The whole interval is validated before the run starts. There is no automatic trimming: a run that
  does not reach its last point is refused, not shortened.
- A trace reaches back only as far as the history's full window keeps the whole step.
- A version `2` run configuration recorded the effective declaration under `site`. Reading one back
  gives what it holds; the declaration a version `2` run was given is not recoverable from it.
- The external format of a plan, a command line and a public API are **not** fixed by this phase.
- The individual `DatasetReplaySession`, the JSON paths and the purely generated route are
  untouched.

## See also

- [Customer datasets](customer-datasets.md) — the workbook, its rules and the single-room session.
- [Multi-room site history](site-history.md) — windows, queries and the output archive.
- [Targeted operations](site-operations.md) — the five orders and their precedence.
- [Architecture](architecture.md) — the input modes, the electrical balance and the units.
