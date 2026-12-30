# Architecture

`cpz-sim-datacenter` is organized as a pure Java backend. The library models the
physical state of a datacenter, loads JSON configuration, runs simulation systems,
and exposes independent snapshots for external consumers.

It does not include Processing or a UI. A future graphical application should
consume this project as a Maven dependency and treat it as a domain/simulation
backend.

## Main Packages

- `com.cpz.sim.datacenter.model`: domain model (`Datacenter`, `Rack`, `Server`, `ServerLocation`, `ServerRole`, `HardwareStatus`, etc.).
- `com.cpz.sim.datacenter.config`: configuration loading contract.
- `com.cpz.sim.datacenter.config.definition`: objects that represent JSON (`DatacenterDefinition`, `RackDefinition`, `ServerModelDefinition`, `ServerDefinition`) plus helpers for effective rack slots.
- `com.cpz.sim.datacenter.config.json`: JSON loading with Jackson (`JsonDatacenterConfigLoader`).
- `com.cpz.sim.datacenter.config.validation`: validation of definitions before building the domain.
- `com.cpz.sim.datacenter.factory`: domain construction, option/provider
  factories, and input-pipeline assembly (`DatacenterFactory`,
  `WorkloadFactorProviderFactory`, `TemperatureSystemOptionsFactory`,
  `ServerHealthOptionsFactory`, `TemperatureInputSourceFactory`,
  `DatacenterInputPipelineFactory`).
- `com.cpz.sim.datacenter.input`: data input modes and telemetry-source contracts.
- `com.cpz.sim.datacenter.workload`: workload strategies (`WorkloadSource` and its implementations).
- `com.cpz.sim.datacenter.temperature`: server thermal state and temperature model contracts.
- `com.cpz.sim.datacenter.health`: health thresholds, alert reasons, and per-server health state.
- `com.cpz.sim.datacenter.system`: systems updated on each tick.
- `com.cpz.sim.datacenter.snapshot`: snapshot DTOs and providers.
- `com.cpz.sim.datacenter.example`: runnable demos.

The multi-room site, its coordinator, the history it keeps of itself and the targeted operations
that intervene in one of its rooms also live in `com.cpz.sim.datacenter.factory`, package-private
and outside the published API. See [Multi-room site history](site-history.md) and
[Targeted operations on a multi-room site](site-operations.md).

## Domain Model

`Datacenter` contains a list of `Rack` and a list of `Server`. During construction
it validates that racks are unique, that each server points to an existing rack,
and that the server slot exists in the referenced rack's effective slot list.

`Rack` represents physical infrastructure:

- `RackCode code`
- `RackLocation location`, composed of `column` and `RackCode`
- `row`, retained as layout metadata
- ordered slot codes

Rack identity is `column + rackCode`. `RackCode` is not globally unique; `C01/R01`
and `C02/R01` are valid distinct racks. Within a single column, a rack code must
remain unique.

`Rack.getSlotCount()` returns the number of effective slots. For legacy
configuration this is the declared `slotCount`; for explicit configuration this is
the size of the `slots` array. `Rack.getSlotCodes()` exposes an immutable ordered
list, and `Rack.hasSlot(String)` performs exact membership checks.

A rack can exist without servers. This makes it possible to model unused physical
capacity.

`Server` represents an installed server:

- `ServerLocation location`, composed of `column`, `RackCode rackCode`, and `slot`
- `ServerConfig config`
- `ServerRole role`
- `HardwareStatus status`
- `utilization`
- `currentPowerWatts`

`ServerRole` is the server's non-null, primary functional role. It is static
metadata: workload, power, temperature, and health systems neither calculate nor
change it. A missing role in `ServerDefinition` is normalized by
`DatacenterFactory` to `GENERAL_PURPOSE`.

Consumers such as `sim-datacenter-ui` read this metadata directly with
`Server#getRole()`. It is intentionally not duplicated in the dynamic energy,
temperature, or health snapshots.

`ServerLocation.code()` derives the server code as:

```text
<column>-<rackCode>-<slot>
```

Examples: `C01-R01-S01` and `C02-R01-S01`.

The `slot` part is opaque. It may be `U01`, `S01`, `GPU-A`, `NETWORK`, or any other
non-blank slot code declared by the rack. The backend does not derive physical
position by parsing the slot text.

The server code is a presentation value, not an identity. Because every
component is opaque and may contain `-`, two different installed positions can
render the same text: `(A, B-C, D)` and `(A-B, C, D)` both produce `A-B-C-D`.
Identity is the `ServerLocation` record, compared by its three components.
Per-server state stores are therefore keyed by `ServerLocation`, and a code that
more than one installed location produces is rejected instead of resolved to an
arbitrary candidate. See [Temperature Model](temperature.md) and
[Server Health](server-health.md).

`Datacenter` exposes location-aware lookup APIs:

```java
Optional<Rack> rack = datacenter.findRack("C01", "R01");
List<Server> rackServers = datacenter.getServers("C01", "R01");
Optional<Server> installed = datacenter.getServer("C01", "R01", "S03");
```

`getServers(...)` throws for an unknown rack and returns an empty immutable list
for a valid empty rack. `getServer(...)` throws for an unknown rack or undeclared
slot and returns `Optional.empty()` when the slot is valid but empty.

`HardwareStatus` supports:

- `OK`
- `ALERT`
- `OFFLINE`

The value loaded from each server's JSON `status` field is its initial state, not
an immutable classification. During simulation, `ServerHealthSystem`
automatically changes non-`OFFLINE` servers between `OK` and `ALERT` according to
their current utilization and internal temperature. `OFFLINE` always has priority
and the health system does not overwrite it.

## Systems

The systems implement `Simulatable` from `cpz-sim-foundation` and are registered in
`SimulationEngine`.

Registration order matters. For the default utilization-driven pipeline without
cooling, the order is:

```text
WorkloadSystem
-> PowerConsumptionSystem
-> TemperatureSystem
-> ServerHealthSystem
-> EnergyConsumptionSystem
```

Snapshot providers are readers of state after the systems update. They are not
simulation systems and do not advance the simulation.

## Data Input Modes

`DatacenterDataInputMode` names the authoritative input variable for the
simulation pipeline.

Whichever mode a room runs in, its authoritative source is either generated from
a seed or read from a recorded workbook. The modes below describe what the source
*is for*; where one comes from is a property of the run, not of the mode, and is
described in [Multi-room replay](site-replay.md).

### UTILIZATION_DRIVEN

`UTILIZATION_DRIVEN` is the original and default pipeline.

```text
WorkloadSystem
-> PowerConsumptionSystem
-> CoolingSnapshotCoordinator
-> TemperatureSystem
-> ServerHealthSystem
-> EnergyConsumptionSystem
```

In this mode, server utilization is supplied by `WorkloadSource`. Server power is
derived from utilization through `PowerConsumptionSystem`, and temperature is
derived from power/cooling through `TemperatureSystem`.

### POWER_DRIVEN

`POWER_DRIVEN` uses electrical power as the authoritative input.

```text
PowerInputSystem
-> CoolingSnapshotCoordinator
-> TemperatureSystem
-> ServerHealthSystem
-> EnergyConsumptionSystem
```

In this mode, `PowerInputSystem` writes `Server.currentPowerWatts` from a
`ServerPowerInputSource`. The backend keeps `Server.utilization` populated as an
estimated value derived from current power:

```text
(currentPowerWatts - idlePowerWatts) / (maxPowerWatts - idlePowerWatts)
```

The estimated utilization is clamped to `[0, 1]`. It exists for health checks,
snapshots, and UI compatibility. It should not be interpreted as a measured
utilization signal. Temperature remains derived from power/cooling through
`TemperatureSystem`.

A simulated implementation can use `NoiseServerPowerInputSource`, optionally
with role-based factors through `ServerRolePowerFactorProvider`.

Power input can be simulated at two granularities:

```text
SERVER:
NoiseServerPowerInputSource
-> PowerInputSystem

RACK:
NoiseRackPowerInputSource
-> RackPowerToServerPowerInputSource
-> PowerInputSystem
```

`PowerInputSystem` always consumes a `ServerPowerInputSource`, so it does not
know whether power originated per server or as aggregate rack power. With
`PowerInputGranularity.SERVER`, power is generated directly per server. With
`PowerInputGranularity.RACK`, rack power is generated first and then distributed
to online servers in the rack.

`NoiseRackPowerInputSource` sums idle and maximum power across installed online
servers in each rack. It computes aggregate rack power between aggregate idle and
aggregate maximum power. The activity range is chosen from the dominant online
server role in the rack. `RackPowerToServerPowerInputSource` distributes rack
power to installed online servers using server electrical capacity weights. If
the rack-level input exceeds online server physical capacity, server-level
maximum power clamps apply and the distributed sum may be lower than the rack
input.

### TEMPERATURE_DRIVEN

`TEMPERATURE_DRIVEN` uses observed temperature as the authoritative input. The
backend supports rack-level input and hot-aisle-level input adapted to rack
observations.

```text
RACK:
RackTemperatureInputSource
-> RackTemperatureInputSystem
-> TemperatureSystem state
-> EnergyConsumptionSystem / snapshot providers

AISLE:
AisleTemperatureInputSource
-> AisleTemperatureToRackTemperatureInputSource
-> RackTemperatureInputSystem
-> TemperatureSystem state
-> EnergyConsumptionSystem / snapshot providers
```

`RackTemperatureInputSystem` reads one observed temperature per rack and applies
it to installed online servers in that rack. It infers server power from a
clamped temperature ratio:

```text
(observedRackTemperatureCelsius - ambientTemperatureCelsius)
/ (maxReferenceTemperatureCelsius - ambientTemperatureCelsius)
```

The ratio is clamped to `[0, 1]`, then mapped onto each online server's
`idlePowerWatts..maxPowerWatts` range. Server utilization is inferred from that
power through the same `Server.estimateUtilizationFromCurrentPower()` path used
by power-driven input. An offline server is handled apart: it keeps zero
utilization, and its delivered power is zero when it is offline by operator or
initial status and `shutdownPowerWatts` while it is thermally `SHUTDOWN`. A
server offline by operator command is skipped entirely, so its source is not read
and its observed temperature is not written; a protection shutdown keeps
receiving the observation, which is how recovery can be evaluated in this mode.
Rack temperature input can come from fixed/manual values through
`MapRackTemperatureInputSource` or from smooth deterministic backend simulation
through `SimulatedRackTemperatureInputSource`.
Hot-aisle temperature input follows the same inference policy after
`AisleTemperatureToRackTemperatureInputSource` resolves each rack to a hot-aisle
code. `TemperatureInputSourceFactory` wires
`AisleTemperatureToRackTemperatureInputSource` with
`SimulatedAisleTemperatureInputSource`; when `layout.hotAisles` is present it
uses the configured mapping, and when it is absent it keeps
`StandardHotAisleCodeResolver` as a standard/demo fallback:

```text
C01       -> HA01
C02 / C03 -> HA02
C04 / C05 -> HA03
C06 / C07 -> HA04
C08       -> HA05
```

`AISLE` means hot aisle, not cold aisle. Columns sharing the same hot aisle
receive the same base observed temperature for the same tick. Per-rack
differences within one hot aisle would require a future model for gradients,
multiple sensors, distance to extraction, localized recirculation, or similar
effects. `StandardHotAisleCodeResolver` is only a fallback for the demo layout;
arbitrary layouts should configure `layout.hotAisles`.
The default maximum reference temperature is `85.0 C`; it is only an inference
reference for normalizing the ratio above. It is not a universal health limit
and does not replace the server-health temperature thresholds.

The current implementation intentionally does not model per-slot gradients,
room-level input, or server-level temperature telemetry.

`TemperatureInputSourceFactory` is the productive factory for temperature input
sources by `TemperatureInputGranularity`. `DatacenterInputPipelineFactory` is
the productive assembly point for registering input systems by
`DatacenterDataInputMode`. UI and telemetry consumers should delegate to it
instead of duplicating local `WorkloadSystem`, `PowerConsumptionSystem`,
`RackTemperatureInputSystem`, or `TemperatureSystem` registration logic.
`DatacenterDataInputModePlanner` remains useful when consumers need to inspect
which state transitions a mode expects without registering systems. JSON
definitions default to `UTILIZATION_DRIVEN` when `dataInputMode` is omitted.

## Causal Order

The input-side systems differ by mode:

```text
UTILIZATION_DRIVEN:
WorkloadSystem
-> PowerConsumptionSystem
-> TemperatureSystem

POWER_DRIVEN/SERVER or POWER_DRIVEN/RACK:
PowerInputSystem
-> TemperatureSystem

TEMPERATURE_DRIVEN/RACK or TEMPERATURE_DRIVEN/AISLE:
RackTemperatureInputSystem
```

After the active input-side pipeline has updated utilization, power, and
temperature state, common downstream systems can run:

```text
ServerHealthSystem
-> EnergyConsumptionSystem
-> snapshot providers
```

In `TEMPERATURE_DRIVEN`, `RackTemperatureInputSystem` writes the observed or
adapted temperature directly into `TemperatureSystem` state. Do not register
`TemperatureSystem` afterward as a simulatable in the same tick, because that
would recalculate temperature from power and overwrite the observed input.
Snapshot providers such as `EnergyConsumptionSnapshotProvider`,
`TemperatureSnapshotProvider`, and `HealthSnapshotProvider` read the resulting
state and build immutable DTOs.

If this order is changed, power, temperature, health, or energy values may not
represent the same tick.

`ServerHealthSystem` produces `OK` when no monitored condition is active and
`ALERT` when utilization, temperature, or both have an active alert. Each
condition uses configured activation and clearing limits, with hysteresis between
them. The system also retains the active reasons in `ServerHealthState`.

## Snapshot Ownership

Each simulation concern owns its own state and snapshot model.

- `EnergyConsumptionSystem` exposes energy data through `EnergyConsumptionSnapshotProvider`.
- `TemperatureSystem` exposes temperature data through `TemperatureSnapshotProvider`.
- `ServerHealthSystem` exposes status, alert reasons, utilization, and temperature through `HealthSnapshotProvider`.

There is intentionally no global `DatacenterSnapshot` at this stage.

Static server metadata such as `ServerRole` remains on the domain `Server`; these
snapshots contain only the state owned by their simulation concern.

Providers that include a server status read the current `Server.status`. When
they are invoked after the complete pipeline, that value is the status calculated
by `ServerHealthSystem` for the tick, except that an existing `OFFLINE` status is
preserved.

## Current Energy Rules

In `UTILIZATION_DRIVEN`, the power of an operational server is calculated
linearly between `idlePowerWatts` and `maxPowerWatts`:

```text
idlePowerWatts + utilization * (maxPowerWatts - idlePowerWatts)
```

That expression is the *requested* power. `Server.updatePowerConsumption()` then
applies the availability rule to obtain the delivered `currentPowerWatts`: `0.0`
for a server offline by operator or initial status, `shutdownPowerWatts` while it
is thermally `SHUTDOWN`, and the throttled cap while it is `THROTTLED`. Only the
delivered value reaches cooling, temperature, energy and snapshots. See
[Thermal protection](thermal-protection.md#availability-delivered-load-and-effective-power).

In `POWER_DRIVEN`, `PowerInputSystem` supplies the requested power from a
`ServerPowerInputSource` and the same availability rule produces the delivered
value. It does not call the source for an `OFFLINE` server; it writes a request
of `0 W`, replacing whatever was stored, and the limit still yields the standby
power for a thermally shut-down server. Writing a request and applying a limit
are different operations: only the first changes what
`Server.getRequestedPowerWatts()` reports.
The backend then estimates utilization from the delivered power so existing
snapshots and health checks continue to receive a utilization value. The
`ServerPowerInputSource` may be direct server-level input or a rack-level
adapter.

`EnergyConsumptionSystem` accumulates electrical energy in Wh from the delivered
power of every installed server:

```java
double elapsedHours = tick.deltaSeconds() / 3600.0;
double totalPowerWatts = datacenter.getServers().stream()
        .mapToDouble(Server::getCurrentPowerWatts).sum();
consumedEnergyWh += totalPowerWatts * elapsedHours;
```

Three properties of that sum matter to a consumer:

- It iterates **every installed server**, with no online filter, so the standby
  power of a thermally shut-down server is counted. Filtering by online status
  would silently drop it.
- Each `Server.getCurrentPowerWatts()` is a `float`, so the precision of the
  origin value is single precision; the sum and the Wh accumulator are `double`.
  Accumulating in `double` does not improve the per-server value, it only avoids
  compounding the error of the addition over long runs. This is also why
  `Datacenter.getTotalItPowerWatts()`, which accumulates in `float`, is not the
  expression this system uses.
- It accumulates simulated time, not real time. `reset()` returns the ledger to
  `0.0 Wh` without rewinding the simulation clock.

### Quantities and units

Four different quantities appear in the captures and must not be mixed:

| Quantity | Unit | Where |
| --- | --- | --- |
| Electrical power | W | `EnergyConsumptionSnapshot.totalItPowerWatts()`, `CoolingSnapshot.totalElectricalPowerWatts()`, `DatacenterOperationalSnapshot.currentItPowerWatts()` and `coolingPowerWatts()` |
| Accumulated electrical energy | Wh, with kWh accessors | `EnergyConsumptionSnapshot.consumedEnergyWh()`, `FacilityEnergySnapshot.consumedItEnergyWh()` and its cooling and facility totals |
| Thermal power | W | `CoolingZoneSnapshot.generatedHeatWatts()`, `availableCoolingCapacityWatts()`, `coolingDeficitWatts()` |
| Integrated thermal energy | J | the coupled ledger in `CoupledRoomThermalSnapshot`, including `removedHeatJoules` and `energyBalanceResidualJoules()` |

Thermal removal in watts or joules is not electricity consumed. The electrical
cost of the cooling equipment is its own `ratedElectricalPowerWatts` while
enabled, which is what reaches `coolingPowerWatts()` and the facility ledger.

### Two IT accumulators

Two systems integrate IT electricity, and they are deliberately separate:

- `EnergyConsumptionSystem`, registered as the last stage of the tick, which
  feeds `EnergyConsumptionSnapshot.consumedEnergyWh()`;
- `CoupledRoomTemperatureSystem`, which keeps its own `consumedItEnergyWh` while
  solving the coupled thermal step, together with separate room and rack cooling
  accumulators, and publishes them as `FacilityEnergySnapshot`.

They integrate the same delivered server power over the same ticks, so they are
two views of one quantity, not two contributions. Adding
`EnergyConsumptionSnapshot.consumedEnergyWh()` to
`FacilityEnergySnapshot.consumedItEnergyWh()` double-counts the IT term; the
facility total already includes it, as
`consumedFacilityEnergyWh() = consumedItEnergyWh() + consumedCoolingEnergyWh()`.

Because they are independent accumulators they must be reset together.
`SimulationEngine.reset()` visits both registered systems, but a consumer that
resets only one gets ledgers covering different intervals. The operational
provider detects exactly that: when both captures are supplied it compares the
two IT energies and rejects a difference above `1e-8 Wh + 1e-9` relative,
reporting that the two systems must share the same integration and reset
interval.

### Facility power, PUE and partial information

`DatacenterOperationalSnapshotProvider` combines the captures of one completed
tick. Absence is not zero:

- with no cooling capture at all, `coolingPowerWatts()`,
  `totalFacilityPowerWatts()` and `pue()` are `NaN`. That says the information is
  missing, not that cooling consumes nothing;
- with a cooling capture whose units are all disabled, the electrical power is a
  real `0.0 W` and the facility total equals the IT power.

`FacilityEnergySnapshot` offers two different ratios, each with its own
denominator:

```text
pue()       = (currentItPowerWatts + coolingPowerWatts()) / currentItPowerWatts
energyPue() = consumedFacilityEnergyWh() / consumedItEnergyWh()
```

`pue()` is instantaneous, built from the watts of that tick. `energyPue()` is
cumulative, built from the energy integrated since the ledger last started. They
answer different questions and become `NaN` under different conditions:

- with cooling data available and zero cooling electricity, `pue()` is `1.0`
  **only while IT power is positive**;
- with zero instantaneous IT power, `pue()` is `NaN` because its denominator is
  zero, even though `energyPue()` can still be defined from the IT energy already
  accumulated;
- with no accumulated IT energy, `energyPue()` is `NaN` regardless of the
  instantaneous values.

The two coincide whenever the facility-to-IT ratio stays the same, which is a
weaker condition than constant loads. Two ticks of `1,000 W` IT with `200 W` of
cooling and then `2,000 W` IT with `400 W` of cooling both give `pue()` and
`energyPue()` of `1.20`, even though the electrical load doubled. When that
ratio changes, instantaneous and cumulative PUE may differ.

`DatacenterOperationalSnapshot.pue()` is the instantaneous form, and it is `NaN`
both when no cooling data exists and when `currentItPowerWatts` is zero.

Room and rack cooling are separate electrical origins and remain distinguishable:
`roomCoolingPowerWatts` against `rackCoolingPowerWatts` in the facility ledger,
and `roomCoolingSnapshot()` against `rackCoolingSnapshot()` in the operational
view. A unit code may not appear in both captures. When both are present their
electrical powers must add up to `coolingPowerWatts()`; when only one origin was
captured, that partial value may be below the total but never above it, which is
the partial-information contract: a consumer may publish what it has without
claiming it is everything.

Rack cooling is additionally bound to the thermal model: a rack cooling capture
requires a room-air capture, because a local rack node rejects its heat either
into the common room, `HeatRejectionDestination.ROOM`, or outside the modeled
room, `EXTERNAL`. That choice changes where the heat goes, not the electricity
consumed, so two runs can show identical facility energy and PUE with different
room temperatures.

## Current Limits

- Preliminary API.
- The per-server value is a simplified representative internal model. Room air
  and local rack air are separate optional states, not that value; which of them
  exists depends on the configuration. See
  [which thermal model is in effect](temperature.md#which-thermal-model-is-in-effect)
  for the combinations the backend accepts and the ones it rejects.
- Cooling is a simplified zone-level model.
- No detailed rack-to-rack thermal coupling.
- No advanced electrical model: the electrical balance is the sum of delivered
  server power plus the electrical power of the cooling equipment that was
  captured, with no distribution losses, conversion efficiency or power factor.
- No UI.
- No result persistence.


## Thermal protection control

An optional `ServerThermalProtection` profile belongs to each `ServerConfig` and
is loaded from `serverModels[].thermalProtection`. `Server` owns protection state,
requested versus delivered load, and the distinction between operator OFFLINE
and protection-owned SHUTDOWN. `ServerThermalProtectionSystem` is a pre-input
controller in power-derived factory pipelines. It samples the previous completed
temperature and holds its decision throughout the new tick so cooling, thermal
integration, energy and snapshots consume the same effective power. Observed
temperature input systems evaluate protection while preserving observations.

Health evaluation remains a separate projection with its original thresholds;
`ServerHealthSnapshot.thermalProtectionState()` carries the new operating state.
See [Thermal protection](thermal-protection.md) for timing resolution, recovery
ownership, telemetry semantics and configuration.


## The published surface, and what is internal

Two different things live in `com.cpz.sim.datacenter.factory`, and they are governed by different
rules.

**Public API** is what a consumer outside the package compiles and links against: the loaders,
`DatacenterFactory`, the model, the systems, the snapshots, `DatacenterSimulationComposition` and
the single-room `DatasetReplaySession`. A change to any of those signatures is a source or binary
break for every consumer, and is treated as one.

**Internal** is everything the multi-room work added — `DatacenterSiteCoordinator`, its history,
its archive, its targeted operations and its replay plan — all of it package-private. None of it
appears in the library's published signatures, so none of it can break a consumer outside the
package, and the three documents that own those topics say so at the top of each page.

The distinction is worth stating because it decides what a change costs. A rule that governs when a
finished replay run accepts a targeted order, for example, changes behaviour that no consumer
outside the package can reach at all.

**How this is checked, rather than asserted.** Comparing two revisions means dumping every
signature, constructor, descriptor and visibility of every compiled class of each one and diffing
the two dumps; a consumer compiled against one revision is then run, **without recompiling**,
against the classes of the other, in both directions. That is a local, reproducible procedure, and
a revision that claims compatibility should have been through it. It is not the same as saying that
the public types were not edited, because a widened parameter, a narrowed return or a changed
visibility can all pass a reading and fail a link.
