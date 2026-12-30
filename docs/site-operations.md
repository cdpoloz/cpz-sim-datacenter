# Targeted operations on a multi-room site

How one entity of one room is intervened in between two ticks, without breaking the coordination
of the site. This page owns the topic; the pages it links to own theirs and are not repeated here.

> **Internal.** Everything described here lives in `com.cpz.sim.datacenter.factory` with
> package-private visibility, next to `DatacenterSiteCoordinator`. None of it is public API, none
> of it appears in the published signatures of the library, and the whole of it can change without
> a source or binary break for any consumer outside the package. The public single-room route is a
> different thing and is untouched: a consumer that owns its own engine goes on reading
> `DatacenterSimulationComposition` and calling `CoolingSystem.setEnabled(...)` itself, as
> [Getting started](getting-started-ui.md#one-composition-per-simulation) describes.

## What it is for

A site advances as a whole. `DatacenterSiteCoordinator.step()` moves every room one tick and
publishes one pair of tick and snapshot; nothing else moves it. Operating a real installation needs
something else as well: putting a cooling unit out of service, switching a server off, asking a
shut-down server to come back — one entity, one room, between two ticks.

Three families are in scope, and nothing else:

| Family | Order |
| --- | --- |
| Room cooling | `setRoomCoolingUnitEnabled(room, unitCode, enabled)` |
| Dedicated rack cooling | `setRackCoolingUnitEnabled(room, unitCode, enabled)` |
| Server availability | `powerOffServer(room, location)`, `powerOnServer(room, location)`, `requestServerThermalRestart(room, location)` |

Mass orders, equipment reset, topology, physical parameters, inputs, load, power, temperature,
datasets and replay are **not** in scope, and no order stands for any of them.

## Identity: the room is never implied

Every order names a `RoomCode`, **including on a site that owns a single room**. There is no
default room, no active room, no search across rooms and no selection by name, ordinal or position.
Matching is exact: `ROOM-01`, `room-01` and `ROOM-01 ` are three different codes, and none is
trimmed or folded into another.

Inside the room, the entity is named by what identifies it there:

- a cooling unit, of either family, by its **local unit code**;
- an installed server by its `ServerLocation` — column, rack code and slot, each an opaque code.

Nothing is derived from the rendered text of a location. Two positions whose `code()` happens to
read the same are different positions.

### Example: the same codes in two rooms

`data/config/datacenter-multiroom.json` declares two rooms that repeat their local codes, which is
exactly the case an order must not get wrong:

| | `ROOM-01` | `ROOM-02` |
| --- | --- | --- |
| `SUPPLY-C01-C02` | declared, **out of service** initially | declared, **in service** initially |
| `EXHAUST-C01` | declared, out of service | declared, in service |
| `SUPPLY-C05-C06` | declared | absent |
| `EXHAUST-C04` | absent | declared |
| server `C01/R01/S01` | installed, model `SRV-DEMO-001` | installed, model `SRV-AI-001` |

So `setRoomCoolingUnitEnabled(ROOM-02, "SUPPLY-C01-C02", false)` takes one unit out of service and
leaves the identically named unit of `ROOM-01` exactly as it was; and
`powerOffServer(ROOM-01, C01/R01/S01)` switches off a different machine from the one the same
location names in `ROOM-02`. A code one room declares and another does not is refused in the second,
however valid it is in the first.

## Temporal order: an order is not an advance

An order applies **synchronously, between two ticks, on the thread that owns the site**. It is
never queued and never deferred, so the next order sees the state the previous one left. What it
does not do is move the site: no tick is confirmed, no input sample is read, no capture is taken, no
publication is replaced and no history row is written.

A new effect is therefore visible only in the **next confirmed tick**, and never earlier.

```
tick 1 confirmed ────────────────────────────── tick 2 confirmed
       │                                               │
       │  lastCompletedTick() == 1                     │  lastCompletedTick() == 2
       │  lastSnapshot()      == snapshot of 1         │  lastSnapshot() == snapshot of 2
       │                                               │
       ├─ setRoomCoolingUnitEnabled(ROOM-01, …, true)  │
       ├─ powerOffServer(ROOM-02, C01/R01/S01)         │
       ├─ setRoomCoolingUnitEnabled(ROOM-01, …, false) │   ← the last of two opposite
       │                                               │     orders is the one that stands
       │  nothing above changed the published pair,    │
       │  the confirmed tick or the history windows    │   the three effects appear here,
       │                                               │   together, as part of tick 2
```

An order given **before the first step** is admitted too: a site at the origin is at rest, and the
order simply takes effect on tick 1. It creates no snapshot of tick 0, because no step ran.

## Errors: refused, or failed after it began

Two outcomes, kept rigorously apart, because they call for different things from the caller.

| | Refused | Failed |
| --- | --- | --- |
| When | during validation, before anything is touched | once the change had begun |
| Carries | `SiteOperationRejection` | `SiteOperationFailure` |
| Thrown as | `SiteOperationRejectedException`, an `IllegalStateException` | `DatacenterSiteOperationException`, wrapping the original cause once |
| The site | unchanged, and goes on accepting work | `FAILED`, and requires a restart |
| The entity | untouched | **may hold a partial change**; nothing is rolled back |

A rejection says which order was refused, in which room, on which entity and why, as values rather
than as a sentence; absence is reported as an empty `Optional`, never as a blank code. The reasons
cover a missing argument, an unknown room, an unknown unit, a unit of the other cooling family, a
room with no dedicated rack cooling, an unknown position, a declared but empty slot, the two
forbidden transitions below, and a site that cannot accept work at all.

### The requested target, not the resolved one

A rejection reports what the caller **asked for**, and it reports all of it, whatever stage refused.
That matters most where it is least obvious: a refusal raised *before* anything was looked up still
names the room and the entity, because those are the arguments of the request being turned down.

| | Requested target | Resolved target |
| --- | --- | --- |
| Lives in | `SiteOperationRejection` | `SiteOperationFailure` |
| Exists | from the moment the call is made | only once execution has begun |
| Built from | the caller's arguments, unchanged | what the resolution actually found |
| A room code in it means | the caller named that room | the site declares that room |
| Rack location | never present | present for a dedicated-cooling order |

So an order that names an unknown unit in an unknown room comes back with **both** codes, and two
orders that differ only in the unit they name come back as two different refusals. Echoing an
argument is not a claim that it exists: the **reason** says what was wrong, and
`SITE_NOT_OPERABLE` in particular says the site never looked. Nothing is derived to fill a gap
either — no `RackLocation` is computed for a code that resolved to nothing, and a datum is absent
only when it was `null`, when the order takes no target of that kind, or when the request named no
entity at all.

A site cannot accept work when it is `FAILED`, when it is closed, while it is advancing, while it is
being restarted, while it is in the execution phase of another order, and **once its replay plan has
finished**. Those are refused before the room is even looked up, so an unusable site never reveals
whether the room exists — it reports the arguments it was given and a reason that says it did not
consult them. A refusal is **not an attempt**: it records no diagnosis, releases no guard and never
puts a site into `FAILED`.

### The end of a plan

A run whose plan is complete is still `ACTIVE`, open and healthy. There is no fourth state. What it
will never do again is confirm a tick — and an order becomes visible in the **next** confirmed tick
and never earlier. Carrying one out anyway would change an entity on a site whose published pair can
no longer move, leaving it in a state no capture ever recorded and no query can report.

So all five orders are refused there, with the same `SITE_NOT_OPERABLE` the other guards use,
before the room and the entity are looked up. An order naming a room the site does not declare
comes back with that reason rather than with `UNKNOWN_ROOM`, because the site never looked.

Only orders are blocked. Queries, `close()`, `retryArchive()` and `restart()` all go on working,
and a `restart()` opens a run that accepts orders again from its origin. A site with **no** plan is
never finished, so none of this reaches the purely generated route. See
[Multi-room replay](site-replay.md#advancing-and-the-end).

What a failure leaves untouched is as much part of the contract as what it stops: the last confirmed
tick, the snapshot published with it, the history of the run and the durable archive stay exactly as
the last complete advance left them. No advance is invented to carry the failure, and the three
diagnoses — advance, restart, operation — never overwrite one another.

## Thermal recovery

Availability and thermal protection own the same `OFFLINE` status for different reasons, and the
orders tell them apart by the **protection state**, never by the status alone.

- **Power off** works in every case, thermal shutdown included. It takes the server over, which
  cancels the automatic recovery and any restart already asked for.
- **Power on** restores what an operator took away. It is refused outright while the server is in
  thermal shutdown, because it would be a way round the model's own conditions. A server that is
  already operating is left exactly as it is — the order does nothing at all, so repeating it cannot
  write a healthy status over an alert the health stage raised.
- **Request a thermal restart** records that an operator wants the server back. It is a request, not
  a restart: the protection controller still requires the temperature to have fallen to the restart
  threshold and the minimum shutdown time to have passed, and the request waives neither. Under an
  automatic policy it adds nothing; under a manual one it is what the controller is waiting for. A
  server that is not thermally shut down is refused.

`TEMPERATURE_DRIVEN` does not register `ServerThermalProtectionSystem`; its own telemetry input
stage evaluates protection instead, against the observed temperature. It is a different controller,
not the absence of one, so the same three orders behave there as they do everywhere else. See
[Thermal protection](thermal-protection.md).

## Restart

A successful `restart()` is a reconstruction from the original definition, step and seed policy, so
**no intervention survives it**: cooling units are back in the state their definitions declare,
servers in the status their configuration declares, and a pending thermal restart request is gone
with the session that held it. The publication returns to the origin, the history is replaced by an
empty one belonging to a new run with a new identity, and the first confirmation afterwards is tick
1 again. The diagnosis of a failed operation is cleared by a restart that succeeds, and left alone
by one that fails. See [Multi-room site history](site-history.md).

## Visibility in the histories

An order adds nothing to a history and changes nothing already recorded. What it changes is the
values of the ticks that come after it, which reach the history exactly as every other tick does:

- the **reduced** window keeps site, room and aisle rows, so an order that changes cooling power or
  the online count shows there;
- the **full** window keeps whole publications, so rack, column and per-server detail show there for
  as long as the window holds the tick;
- the **durable archive** writes the same gzipped CSV units, with the same columns and the same run
  configuration — the original step, period and seeds, not anything an order changed.

A reduced point stores no per-server detail, and none is invented for it: a server query over a tick
that only the reduced window still holds answers with no rows, while still reporting the level asked
for and whether the subject is a real one. Nothing is recaptured on a query, and no window, format,
limit or column was added for MS07.

## Limits of this phase

The observable guarantee is the state of the site, the confirmed tick, the published snapshot, the
three diagnoses and the history of the current run. Recovering one room on its own, mass orders and
replay are not part of it, and neither is any log of the interventions themselves: a site keeps no
record of the orders it was given, and a development report or a failure diagnosis is not one.

A multi-room user interface is **not** implemented, and nothing here exposes one. These operations
are internal to the package.

## See also

- [Multi-room site history](site-history.md) - the two windows, the archive and the queries an
  order becomes visible through.
- [Multi-room replay](site-replay.md) - what these orders mean on a run driven by recorded
  observations: an order never turns an observation into a consumed input.
- [Architecture](architecture.md) - the tick, the systems and the snapshot ownership rules.
- [Thermal protection](thermal-protection.md) - the shutdown, throttle and restart conditions these
  orders respect.
- [Server health](server-health.md) - which stage owns `ALERT`, and why an order never writes it.
- [Cooling](cooling.md) - what a SUPPLY or EXHAUST unit does once it is in service.
- [JSON Configuration](configuration.md#multi-room-sites) - how a site and its rooms are declared.
