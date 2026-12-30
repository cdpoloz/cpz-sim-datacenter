# Multi-room site history

How a site keeps its own past: in memory, bounded by two windows, and optionally on disk as
gzipped CSV units. This page owns the topic; the pages it links to own theirs and are not repeated
here.

> **Internal.** Everything described here lives in `com.cpz.sim.datacenter.factory` with
> package-private visibility, next to `DatacenterSiteCoordinator`. None of it is public API, none
> of it appears in the published signatures of the library, and the whole of it can change without
> a source or binary break for any consumer outside the package. The traditional single-room
> histories, `DatacenterSimulationHistory` and `HotAisleTemperatureHistory`, are untouched and go
> on serving the route they were written for; see
> [Operational snapshots](operational-snapshots.md#hot-aisle-temperature-history).

## What it is for

`DatacenterSiteCoordinator.lastSnapshot()` retains one publication: the last one. A site history
answers the questions that need more than that - how the site behaved over the last hour, over the
last year, which rack ran hottest at tick 4 712 - without making a consumer hold every publication
itself.

The coordinator **owns** it. Nothing else records into it, clears it or replaces it, and
`history()` hands out `SiteHistoryView`, which can only read.

## The two windows

| Window | Holds | Default | Cost |
| --- | --- | --- | --- |
| Full | whole publications, every rack, server, cooling unit and zone | 60 ticks | about 360 bytes per installed server per tick |
| Reduced | projected points: site, rooms and aisles, numbers only | 525 600 ticks | independent of the server count |

At one minute per tick that is an hour of detail and a year of reduced metrics.
`SiteHistoryPolicy` sets both, `SiteHistoryPolicy.none()` keeps nothing, and the reduced window may
never be shorter than the full one - every tick enters both, so a shorter reduced window would
open a hole in the recent past exactly where the history is richest.

A policy is a bound, not an allocation: a year-long window reserves nothing until the ticks
arrive, and recording a tick is constant work and constant memory however long the run.

## What a row says, and where it comes from

Three kinds of row, each documented field by field - origin, unit and presence - in the Javadoc of
its own type:

- `SiteOperationalRow`: the site. IT powers, cooling power, facility total, instantaneous PUE,
  accumulated IT, cooling and facility energy, energy PUE, installed, online and offline counts,
  the online-weighted temperature and utilization, and the cooling capacity used, available and
  its ratio. **No air**: rooms solve their own and the site never averages it.
- `RoomOperationalRow`: one room. The same figures plus the ambient reference, the solved room
  air, the room and rack cooling energies separately, and the **second** IT accumulator.
- `AisleOperationalRow`: one aisle of one room. Installed, online, the mean temperature of the
  online servers and the maximum over the installed ones, and the power it draws.

Every figure is **copied** from what the publication already published. Powers, PUE and capacity
are not recomputed, the site aggregates are not computed a second time, and absence stays absence:
`NaN` where the model says `NaN`, zero where the model says zero, and never one standing for the
other. The only figure the projection refuses to copy is the online-weighted temperature of a room
with nobody online, which the capture fills with the ambient reading to stay finite and the row
reports as `NaN`; the ambient reading keeps its own field.

The two IT accumulators stay apart, as
[Architecture](architecture.md#two-it-accumulators) requires: adding them double-counts IT.

## Identity

`SiteSeriesIdentity` is read once per run: the run id, the site name, the step, the rooms in
declared order and the aisle codes of each room. Aisle codes, rack codes and server codes repeat
across rooms as a matter of course, so every key in this package is a pair or a triple - `(room,
aisle)`, `(room, column, rack)`, `(room, column, rack, slot)` - and never a bare code. A restart
mints a **new** run id, so the ticks of two runs can never be confused however alike their numbers
look.

`SiteAisleCoverage` reads, once, what the declared aisles actually cover: the columns each names,
the rack columns no aisle covers, the columns more than one aisle claims, and the columns an aisle
names where no rack stands. A shared column is where the two ways of resolving an aisle part - the
group route puts its servers in both aisles, the resolver of
[the traditional history](operational-snapshots.md#hot-aisle-temperature-history) keeps the last
declaration - and it is reported rather than resolved.

## Queries

`SiteHistoryQuery` is a closed, ordered interval of ticks from 1 upwards plus a page size. Six
levels answer it, and the level decides which window has to hold the tick:

| Level | Answered from | Value |
| --- | --- | --- |
| `SITE` | reduced window | `SiteOperationalRow` |
| `ROOM` | reduced window | `RoomOperationalRow` |
| `AISLE` | reduced window | `AisleOperationalRow` |
| `COLUMN` | full window | `ColumnOperationalSnapshot` |
| `RACK` | full window | `RackOperationalSnapshot` |
| `SERVER` | full window | `ServerDetailSample`, the three per-server captures side by side |

A page carries at most its page size, examines at most that many retained ticks, and says where to
continue. Reading never advances, captures, allocates a sample or touches a file.

**Four kinds of nothing, told apart**, because they mean different things:

| What happened | How the page says it |
| --- | --- |
| The subject does not exist | `subjectKnown()` is `false` |
| The ticks are older than the window | `outOfRetention()`, with `oldestRetainedTickIndex()` |
| The ticks are retained but not at this level | a detailed level plus `outOfRetention()`; the reduced levels still answer |
| The measurement itself is absent | `NaN` inside the sample, never a missing sample |

A detailed question whose ticks have left the full window comes back with fewer samples, or none.
It never comes back with the room's figures relabelled as a rack's.

## Recording a tick

`prepare` does everything that can fail - checking the publication belongs to this run and to a
newer tick, projecting the point, growing the ring buffers - and changes nothing a reader can see.
`commit` writes into slots that already exist and cannot fail. So a refused tick leaves the history
exactly as it was, **including the entries a confirmation would have evicted**.

Evicting drops the store's reference and nothing else: every point, row and publication it ever
handed out stays valid and unchanged for as long as its holder keeps it.

## The archive on disk

Off by default. Turning it on takes an explicit destination - there is no default directory and no
path derived from a scenario file - and then every confirmed publication is written by **one
background thread**:

```
<root>/<run id>/<room code>/period-NNNNNN.csv.gz
```

Run, room and period are three levels, as D5-D7 asks. A name that comes from a configuration is
**encoded** into its path segment (anything outside `A-Za-z0-9._-` becomes `%XX` over UTF-8, and a
leading dot too), which rules out `..`, `a/b` and hidden files, cannot collide, and can be read
back so the reader lists the rooms without opening a file.

### Periods

A period is a span of **simulated** time, one hour by default, and a tick belongs to the period
whose half-open interval `(start, end]` holds its instant. With one-minute ticks that gives period
`h` the ticks `[60h + 1, 60h + 60]`: tick 60 closes hour 0 and tick 61 opens hour 1. Dividing the
index by 60 is wrong on every multiple of 60. All of it is `Duration` arithmetic; no wall clock is
read and no number of ticks per period is assumed. A step longer than a period leaves periods with
no tick at all, and no sample is invented for them.

A published period is **complete** when a tick lands exactly on its end, and not otherwise. That is
a question about instants, not about how the block came to be closed: a run that stops on the hour
publishes a whole hour, a run that stops a minute early does not, and a step of seven minutes never
completes an hour at all because no tick of it ever lands there.

### How the run was set up

Beside the units, written once per run before the first of them:

```
<root>/<run id>/run-configuration.json
```

Its first line names the format, its version and the SHA-256 of everything after it, so a document
that was truncated or edited is refused rather than used. Its body holds the run id, the step, the
period length, every room's effective seed and the **whole site declaration as it was given**,
written in the shape `JsonDatacenterConfigLoader.loadSite` already reads - recovering a run means
handing that member to the loader. Nothing in it records a path: a site built in code is preserved
exactly like one loaded from a file, and a file that existed may not exist later.

A run driven by recorded observations adds two things beside the declaration: what each room
actually ran with, and which datasets drove it. Both are described in
[Multi-room replay](site-replay.md#what-a-replaying-run-writes-down), which owns that topic. The
document is at version `3`; versions `1` and `2` are still read, and what an older version did not
record comes back absent rather than guessed.

It is published atomically and never overwritten, by the same rule units follow. A unit on disk
with no record of how its run was set up is a unit nobody can reproduce, so **nothing of a run is
durable until its configuration is**.

### What a unit holds

Version 1 of the format: seven sections and 130 columns, documented in `SiteArchiveSchema` with
every rule about UTF-8, quoting, lists, numbers and absence. A unit is self-contained - it repeats
the run id, the site, the room, the step, the period length and **the seed that room was built
from** - and names no file, because a scenario does not have to come from one.

- `run` and `meta`: the run and the unit, with the real tick range and a row count per section, so
  a truncated file is caught by counting;
- `room_tick`: the room, with its exact elapsed time in seconds **and** in nanoseconds;
- `rack_tick`, `server_tick`: every rack and every server, with status, alerts, utilization, its
  three powers and its own temperature;
- `cooling_unit_tick`, `cooling_zone_tick`: room and rack equipment, told apart by `kind`, and the
  zones.

A `double` is written with `Double.toString` and reads back bit for bit, `NaN` and the infinities
included. An empty field is **absence** on a nullable column and **the empty string** on a required
one: that is what keeps a server with no alert, whose `alert_reasons` really is empty, from coming
back as a server whose alerts are unknown. The rule is sound only while no nullable text column can
legitimately hold the empty string, and none can.

### Publishing, and what is guaranteed

Write to `period-NNNNNN.csv.gz.tmp` in the destination directory, finish the gzip stream so its
trailer is there, synchronise the descriptor, move atomically onto the final name, synchronise the
directory. A reader therefore sees a whole unit or no unit, never half of one.

Writing the same period again is allowed and does nothing twice: the content already there is read
back and compared, and identical means success. **Different means refusal**, and the file that was
there is kept. Nothing valid is ever overwritten, and nothing is ever deleted, rotated or purged -
if space runs short the result carries a warning and that is all.

A site period is **not available** until every declared room has published it. Rooms publish
independently and the site-level statement waits for all of them.

### Warnings, and what the archive will not promise

Three things are reported without stopping anything: a destination running out of room, free space
that could not be read at all, and a directory entry that could not be synchronised. The first two
are news. The third is different in kind - the bytes of the unit are on the device and the archive
**cannot promise** its name would survive a crash - so that tick is published and **not** counted
as durable, and `lastDurableTickIndex()` does not move for it.

The owner reads them through `archiveWarnings()`, a bounded window of the most recent ones.
`droppedArchiveWarningCount()` says how many older ones were let go, because a bounded window that
lost the count as well would be a silent one. Nothing is ever deleted, rotated or purged.

A directory that will not synchronise is said **once**, not once per period: repeating one sentence
on every tick would push everything else out of a bounded window. What the owner reads instead is
that the durable point has stopped moving. The obligation itself does not live in that window - it
is kept by the writer, retried on every later call and on close, and said again only if the
directory fails anew after having worked. One successful synchronisation of a directory clears
everything that directory owed, because what is pushed to the device is its whole set of entries.

### Failures, retry and durability

Published in memory and persisted on disk are two different things. `lastCompletedTick()` says how
far the site has got, `lastDurableTickIndex()` how far the disk has, and they differ while a period
is open.

**The durable point is a prefix, not a high-water mark.** It is the last tick of the continuous run
of periods that every room has published, with no directory entry still owed and with the run
configuration itself on the device. Three things that look like durability are not:

- a later period going down cleanly while an earlier one is still owed - a prefix with a hole in it
  is not a prefix, and the point waits for the hole;
- a unit found already on disk with exactly the right bytes - identical content proves nobody is
  putting two different things under one name, and says nothing about whether that name ever
  reached the device, so the directory is synchronised again before the unit counts;
- the units of a period being down while the copy of **how the run was set up** is not. A unit
  nobody can reproduce is not a durable record of anything, so until that one file and its
  directory entry are on the device the run has no durable prefix at all.

The writer is what knows all of this, so the writer is what states the number; the archive only
keeps it monotone.

**A close that leaves a name owed does not finish.** Once the open period is down, every tick the
archive accepted should be inside the durable prefix; while it is not, the run owes the device
something, and saying "closed" over that would be the same promise the archive could not make for
a tick. So the close asks the sink once more - settling an owed name writes nothing, needs no tick,
no queue and no writer thread - and if it is still owed the close fails like any other archive
failure, keeping the diagnosis, the obligation and anything still queued. `retryArchive()` settles
it and the close that follows finishes. A restart closes the run that ends before opening the next
one, so a run that still owes cannot be quietly replaced either.

**The bound on what the writer follows is 1,024 unsettled periods**, and reaching it is a reason to
stop writing rather than to stop following. A period nobody follows is a period nobody can ever
promise, so the writer asks the device once more for everything it is owed and, if that frees
nothing, it stops **before writing**: the controlled stop of D11, not the ordinary queue wait of
D9. Nothing of that period is written, the open blocks are kept, the publication stays at the head
of the queue and the owner hears about it at its next barrier. Settling the obligation and
retrying picks the run up exactly where it stopped, the periods behind it settle at once and the
prefix runs the whole way again.

The owner takes room in the queue **before** confirming a tick, so handing it over afterwards
cannot fail: a rejected tick can never be queued and an accepted one can never be lost. A full
queue makes the owner wait on a condition - never spin - and it is woken by the writer, by a
failure, by a close or by an interrupt. The writer never waits for the owner and never calls back
into the engine.

At the first failure the writer stops and **keeps** what it could not write, at the head of the
queue, with everything behind it. The site sees it at its next barrier - the next advance, a close
or a restart - and refuses to run further ahead of a disk it cannot write; the ticks already
confirmed stay confirmed and the history in memory is untouched. `retryArchive()` starts again from
that same publication, and a unit already on disk is recognised rather than written twice.

A retry is **effective whether or not the writer is still there**. While it is, clearing the
failure is enough: it is parked on that condition and picks the work up again. Once it has stopped -
a close joined it - there is nobody left to signal, so the retry finishes the work on the calling
thread. Answering "yes" and quietly abandoning a confirmed tick is the one outcome that is not
allowed. If the obstacle is still there the retry fails again, keeps everything, and the close that
follows says so where it can be seen.

Closing is explicit and idempotent: it drains the queue, publishes the partial period, stops the
thread and lets go. A failure nobody resolved stops the partial period from being published -
nothing is emptied before somebody has decided what to do about it. A restart drains and closes the
run that ends before opening the one that begins, so no publication can land in the wrong run's
files.

**The limit of durability**: nothing in the queue survives the process. A publication that is
queued and not yet written is gone if the JVM stops. What is promised is that whatever is on disk
is a whole unit, and that the owner can always find out how far that goes.

Nor is a tick durable merely because it has been confirmed. `lastCompletedTick()` and
`lastDurableTickIndex()` answer two different questions, and the second waits for the period the
tick belongs to to have closed and gone down: a run stopped part-way through a period has its last
ticks confirmed and **not** durable, and draining the queue does not change that. The period is a
span of **simulated** time, decided by the engine's `step · tick`, so a run driven by recorded
observations maps its ticks to periods by that clock and never by the UTC instant its grid asked
for — the two differ as soon as the grid does not start on a period boundary.

### Reading it back

`SiteArchiveReader` lists runs, rooms and periods, reads and verifies a unit - magic, version,
sections, headers and row counts - and answers interval queries for a server, a rack's servers or a
room. `inspect` reports what is missing, what is broken and what temporary files were left behind,
and reports them rather than removing them: deciding to delete is a person's decision.

An interval query answers with a `SiteArchiveQueryResult`, not a bare list, because over an archive
a short answer can mean five different things: a unit never written, a unit written and broken, a
period that legitimately held no tick, an interval the run had not reached yet, and a subject with
nothing to say. The result carries the spans it **covered**, the **gaps**, whether the
interval reached past either edge of what is held, and the units it could not read.

`gaps` is the **complement of the coverage inside the interval that was asked for**, so a hole at
an edge counts exactly like a hole in the middle, and an interval that falls entirely inside a
missing period is all gap rather than no gap at all. `complete()` is then simply no gaps and no
defects; `missingBefore` and `missingAfter` no longer decide it and say only **why** an edge is
missing - the archive does not reach that far back or forward, as opposed to a unit that should be
there and is not. `describeShortfall()` says the rest in words. A period the step jumped over is
not a gap: what is owed is continuity of ticks, not a file per period.

Queries resolve which periods can hold the ticks **before** opening anything: the step and the
period length come from the run configuration and a tick's instant is `step * tick`, so a one-hour
question over a year-long archive opens the unit it needs and not the eight thousand it does not.
Without a configuration it falls back to reading each unit's header, a few hundred bytes instead of
the whole unit.

Every query is keyed by the whole identity. A rack code is unique inside a column, not inside a
room, and a server code inside a room, not inside a site; the room is checked from the file's own
`room_code` and not only from its path.

## What is bounded

| What | Bound |
| --- | --- |
| Full window | `fullWindowTicks` publications |
| Reduced window | `reducedWindowTicks` points |
| Archive queue | 8 confirmed publications, plus the one in flight |
| Archive open block | `period / step` publications per room |
| Warning window | the 64 most recent, with the dropped ones counted |
| Periods the writer still follows | one per period that is not settled - zero in a healthy run, never one per period of the run, and never more than 1,024, which is where it stops rather than grows |
| Warnings carried over a failed call | the 64 most recent, so a partial retry loses none of the recent ones |

A query costs the units it actually overlaps, plus the run configuration and two header reads for
the edges.

## Memory, measured

The figures above come from the MS06a audit and are orders of magnitude, not acceptance limits:
about 360 bytes per installed server for a full publication, a reduced row that does not depend on
the server count, and a year of five rooms in the region of a gigabyte. Pick the windows for the
machine the simulation runs on.

A later measurement of the generated route is consistent with them, and is quoted here as an
**observation of one machine** rather than as a capacity this library promises: a run of three
rooms and twelve installed servers, advanced 525 601 ticks with the default windows, held its
525 600 reduced points in about 556 MiB of live heap — in the region of 370 bytes per room per
point — and released all of it on `restart()`. Retention cost memory and not time there: the same
run under windows from `60/525 600` down to `1/1` kept its median tick within three per cent while
the live heap went from 8.1 MiB to 4.1 MiB, which is what "a bound, not an allocation" means in
practice. Measure your own shape before sizing a window from these.

## See also

- [Architecture](architecture.md) - the tick, the systems, the snapshot ownership rules and the two
  IT accumulators.
- [Operational snapshots](operational-snapshots.md) - server groups, the hot-aisle history and the
  rack cooling captures this history projects.
- [Energy Snapshot](energy-snapshot.md) - what the energy figures mean.
- [Targeted operations on a multi-room site](site-operations.md) - how one entity of one room is
  intervened in between two ticks, and how that becomes visible here.
- [Multi-room replay](site-replay.md) - how a run driven by recorded observations is prepared, and
  what it adds to the run configuration this archive writes.
- [JSON Configuration](configuration.md#multi-room-sites) - how a site is declared.
