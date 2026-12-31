# Using the Library from a Maven UI

A UI such as `cpz-sim-datacenter-ui` should consume `cpz-sim-datacenter` as a
library. The UI should not reimplement the datacenter model or calculate power or
energy on its own.

## Maven Dependency

```xml
<dependency>
    <groupId>io.github.cdpoloz</groupId>
    <artifactId>cpz-sim-datacenter</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

These coordinates are the ones declared by the backend `pom.xml`. The group is
`io.github.cdpoloz`, shared with the other CPZ libraries. Earlier revisions used
`com.cpz.sim` and later `com.cpz.sim.datacenter`; neither matches any artifact this
project produces now.

Resolving that dependency brings in, transitively:

- `io.github.cdpoloz:cpz-sim-foundation:0.1.0-SNAPSHOT`
- `io.github.cdpoloz:cpz-utils:0.2.5`
- `com.fasterxml.jackson.core:jackson-databind:2.21.4`
- `org.apache.poi:poi-ooxml:6.0.0`, with its own `compile` dependencies

`cpz-sim-foundation` is not published on Maven Central. If it is not reachable
from a configured repository, install it in the local repository first. The other
three are ordinary Maven artifacts and need no manual installation. JUnit is
declared with `test` scope in the backend and does not reach a consumer.

Processing and `cpz-sim-runtime` are dependencies of the UI, not of this backend.

## Local Installation Order

When the projects are under local development:

1. `cpz-sim-foundation` — required by the backend.
2. `cpz-sim-datacenter` — this library.
3. `cpz-sim-runtime` — required by the UI, unused by the backend.
4. `cpz-sim-datacenter-ui`.

Command to install this project, from the backend repository root:

```bash
mvn clean install
```

The coordinates stay the same across revisions, so an existing local repository
may already hold an older build of `cpz-sim-datacenter:0.1.0-SNAPSHOT`, or an
artifact installed under a former group. Reinstall the revision you intend to
consume and check what actually resolves:

```bash
mvn dependency:tree
mvn dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
```

## One composition per simulation

`DatacenterSimulationCompositionFactory.register(...)` is the single entry point
for an interactive consumer. One call registers the complete tick on the engine
the caller owns and returns a `DatacenterSimulationComposition` holding the
effective systems and the per-tick captures:

```java
DatacenterSimulationComposition composition = new DatacenterSimulationCompositionFactory()
        .register(engine, definition, datacenter, workloadSource, serverPowerInputSource);
```

An overload takes the `ServerHealthOptions` as a last argument when the consumer
resolves thresholds elsewhere, such as from its own properties file; the shorter
call reads them from the definition instead. Both views of
`cpz-sim-datacenter-ui` use the explicit overload: `SimulationManager` for
`ui.mode=CLASSIC` and `RuntimeSession` for `ui.mode=RUNTIME`. They share this
same composition; only the surrounding wiring differs.

What the composition does and does not own:

- it creates every system and resolves every incompatibility before registering
  the first one, so a rejected configuration leaves the engine untouched;
- it registers once, and registration never advances the clock;
- it creates no engine, clock, thread, timer or history, and reads no file;
- the consumer keeps owning the model, the engine and its clock, the input
  sources and the health thresholds.

Register it once per simulation. A second `register(...)` on the same engine
would add a duplicate set of systems that advance the same model twice per step.

### Authoritative input per mode

The factory selects the input systems from `dataInputMode` and the configured
granularities, so a consumer supplies only the source its mode requires:

| `dataInputMode` | Source the consumer supplies | Other argument |
| --- | --- | --- |
| `UTILIZATION_DRIVEN` | `WorkloadSource` | `serverPowerInputSource` may be `null` |
| `POWER_DRIVEN` | `ServerPowerInputSource`, from `PowerInputSourceFactory` for the server or rack granularity | `workloadSource` may be `null` |
| `TEMPERATURE_DRIVEN` | none; the observed rack or hot-aisle telemetry is resolved from the definition | both may be `null` |

A mode never requires the source of another mode. `TEMPERATURE_DRIVEN` is
rejected together with the room-air model.

### Who writes temperature, and who captures cooling

Exactly one registered stage writes server temperature per tick, and exactly one
stage captures cooling. The resulting registration orders are:

```text
UTILIZATION_DRIVEN, uncoupled
  WorkloadSystem -> PowerConsumptionSystem -> cooling coordination
  -> TemperatureSystem -> ServerHealthSystem -> EnergyConsumptionSystem

UTILIZATION_DRIVEN, coupled roomAirTemperature
  WorkloadSystem -> PowerConsumptionSystem
  -> CoupledRoomTemperatureSystem (thermal update and cooling capture)
  -> ServerHealthSystem -> EnergyConsumptionSystem

POWER_DRIVEN, uncoupled
  PowerInputSystem -> cooling coordination -> TemperatureSystem
  -> ServerHealthSystem -> EnergyConsumptionSystem

POWER_DRIVEN, coupled roomAirTemperature
  PowerInputSystem -> CoupledRoomTemperatureSystem
  -> ServerHealthSystem -> EnergyConsumptionSystem

TEMPERATURE_DRIVEN
  RackTemperatureInputSystem (writes the observed temperature)
  -> cooling coordination -> ServerHealthSystem -> EnergyConsumptionSystem
```

`ServerThermalProtectionSystem` is prepended when the configuration enables it
and the input mode admits it.

Consequences for a consumer:

- do not register `TemperatureSystem`, `CoupledRoomTemperatureSystem` or
  `RoomAirTemperatureSystem` yourself after the composition; a second thermal
  writer would overwrite the value the tick already produced;
- do not call `CoolingSystem.tick(...)` or drive a `CoolingSnapshotCoordinator`
  yourself; the cooling of the tick has already run once, and a second execution
  would consume the same heat loads twice;
- on `TEMPERATURE_DRIVEN` there is no separate thermal update at all: the
  observed telemetry is the temperature of the tick.

`composition.temperatureSystem()`, `coolingSystem()`, `rackCoolingSystem()`,
`healthSystem()` and `energySystem()` return the instances the tick actually
uses. They exist so the consumer can read state and issue operator commands such
as `coolingSystem().setEnabled("SUPPLY-01", false)`, not so it can register them
a second time.

### The `cooling` precondition

The composition requires a `cooling` block, because the interactive routes
resolve inlet-air temperature per cooling zone. A definition without it is
rejected with `IllegalArgumentException: the interactive composition requires a
cooling configuration`, and the engine is left with no registered system.

The backend still accepts definitions without `cooling` through the lower-level
route described in [configurations without `cooling`](#configurations-without-cooling).
The minimal JSON in the [README](../README.md#minimal-json-configuration) belongs
to that route. A definition the composition accepts needs the cooling block as
well; the smallest such configuration is:

```json
{
  "name": "Minimal Cooled Datacenter",
  "dataInputMode": "UTILIZATION_DRIVEN",
  "layout": {
    "racks": [
      {
        "code": "RACK-C01-R01",
        "column": "C01",
        "row": "R01",
        "slots": ["S01", "S02"]
      }
    ]
  },
  "serverModels": [
    {
      "modelCode": "SRV-DEMO-001",
      "manufacturer": "CPZ",
      "model": "Demo Server",
      "idlePowerWatts": 100.0,
      "maxPowerWatts": 300.0
    }
  ],
  "servers": [
    {
      "column": "C01",
      "rackCode": "RACK-C01-R01",
      "slot": "S01",
      "modelCode": "SRV-DEMO-001",
      "status": "OK",
      "role": "GENERAL_PURPOSE",
      "workloadFactor": 1.0
    },
    {
      "column": "C01",
      "rackCode": "RACK-C01-R01",
      "slot": "S02",
      "modelCode": "SRV-DEMO-001",
      "status": "OK",
      "role": "AI",
      "workloadFactor": 1.2
    }
  ],
  "cooling": {
    "zones": [
      {
        "code": "ZONE-C01",
        "columns": ["C01"],
        "rackCodes": ["RACK-C01-R01"]
      }
    ],
    "supplyUnits": [
      {
        "code": "SUPPLY-01",
        "ratedAirflowCubicMetersPerSecond": 0.8,
        "ratedElectricalPowerWatts": 400.0,
        "ratedCoolingCapacityWatts": 2000.0,
        "supplyAirTemperatureCelsius": 18.0,
        "influences": [{ "zoneCode": "ZONE-C01", "weight": 1.0 }],
        "initiallyEnabled": true
      }
    ],
    "exhaustUnits": [
      {
        "code": "EXHAUST-01",
        "ratedAirflowCubicMetersPerSecond": 0.6,
        "ratedElectricalPowerWatts": 120.0,
        "influences": [{ "zoneCode": "ZONE-C01", "weight": 1.0 }],
        "initiallyEnabled": true
      }
    ],
    "options": {
      "airDensityKilogramsPerCubicMeter": 1.204,
      "airSpecificHeatJoulesPerKilogramKelvin": 1005.0,
      "initialInletAirTemperatureCelsius": 24.0,
      "maximumRecirculationFraction": 0.95,
      "residualRecirculationFraction": 0.1,
      "effectiveZoneAirVolumeCubicMeters": 200.0,
      "recirculationResponseTimeSeconds": 300.0
    }
  }
}
```

Every zone must contain at least one installed server, the influence weights of
each unit must sum to `1.0`, and all the constraints listed in
[Cooling System](cooling.md) apply. `data/config/rack-cooling-comparison.json`
in the backend repository is a checked-in alternative that additionally declares
`roomAirTemperature` and `rackCooling`, and therefore exercises the coupled
route.

## Complete runnable example

Save the configuration above as `data/config/minimal-cooled-datacenter.json`
under the root of the consumer Maven project, and run `main` from that root.
`Path.of(...)` resolves a relative path against the working directory of the
JVM, not against the class or the jar, so the file has to be under whichever
directory the process is started from. To run from anywhere else, pass the
configuration as the first argument, either as an absolute path or as a path
relative to that working directory. Nothing else is needed beyond the Maven
dependency: this is the whole integration, from loading the definition to
reading a recorded step back out of history.

```java
package example;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.json.JsonDatacenterConfigLoader;
import com.cpz.sim.datacenter.factory.DatacenterFactory;
import com.cpz.sim.datacenter.factory.DatacenterSimulationComposition;
import com.cpz.sim.datacenter.factory.DatacenterSimulationCompositionFactory;
import com.cpz.sim.datacenter.factory.WorkloadFactorProviderFactory;
import com.cpz.sim.datacenter.history.DatacenterSimulationHistory;
import com.cpz.sim.datacenter.history.DatacenterSimulationHistoryRecorder;
import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;
import com.cpz.sim.datacenter.model.Datacenter;
import com.cpz.sim.datacenter.snapshot.DatacenterOperationalSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.EnergyConsumptionSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.HealthSnapshotProvider;
import com.cpz.sim.datacenter.snapshot.TemperatureSnapshotProvider;
import com.cpz.sim.datacenter.workload.NoiseWorkloadSource;
import com.cpz.sim.datacenter.workload.ScaledWorkloadSource;
import com.cpz.sim.datacenter.workload.WorkloadSource;
import com.cpz.sim.foundation.engine.SimulationEngine;
import com.cpz.sim.foundation.time.SimulationClock;
import com.cpz.sim.foundation.time.SimulationTick;
import com.cpz.utils.noise.FractalNoise;
import com.cpz.utils.noise.PerlinNoise;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

/** Minimal consumer: one registration, one recorder, one tick at a time. */
public final class DatacenterIntegrationExample {

    public static void main(String[] args) {
        Path configPath = Path.of(args.length > 0 ? args[0] : "data/config/minimal-cooled-datacenter.json");
        DatacenterDefinition definition = new JsonDatacenterConfigLoader().load(configPath);
        Datacenter datacenter = new DatacenterFactory().create(definition);

        // UTILIZATION_DRIVEN needs a workload source; POWER_DRIVEN needs a power source instead.
        WorkloadSource workload = new ScaledWorkloadSource(
                new NoiseWorkloadSource(new FractalNoise(new PerlinNoise(1234L), 5, 1.0f, 2.0f, 0.5f),
                        0.001, 0.2f, 0.9f),
                new WorkloadFactorProviderFactory().create(definition));

        // The simulation clock fixes how much simulated time one step represents.
        SimulationEngine engine = new SimulationEngine(new SimulationClock(Duration.ofMinutes(1)));

        // One registration builds the whole tick: input, cooling, thermal, health and energy.
        DatacenterSimulationComposition composition = new DatacenterSimulationCompositionFactory()
                .register(engine, definition, datacenter, workload, null);

        DatacenterSimulationHistory history = new DatacenterSimulationHistory();
        DatacenterSimulationHistoryRecorder recorder = new DatacenterSimulationHistoryRecorder(
                new EnergyConsumptionSnapshotProvider(datacenter, composition.energySystem()),
                new TemperatureSnapshotProvider(datacenter, composition.temperatureSystem(),
                        composition.temperatureSystemOptions()),
                new HealthSnapshotProvider(datacenter, composition.healthSystem(),
                        composition.temperatureSystem()),
                new DatacenterOperationalSnapshotProvider(datacenter),
                composition::coolingSnapshot,
                history,
                Optional.empty(),
                composition::coupledThermalSnapshot);

        for (int i = 0; i < 3; i++) {
            SimulationTick tick = engine.step();
            DatacenterSimulationStepSnapshot step = recorder.record(tick);
            System.out.printf(
                    "tick %d | simulated %.0f s | IT %.1f W | energy %.6f kWh | avg server %.3f C | cooling %s%n",
                    step.tickIndex(),
                    step.elapsedSeconds(),
                    step.energySnapshot().totalItPowerWatts(),
                    step.energySnapshot().consumedEnergyKWh(),
                    step.temperatureSnapshot().averageTemperatureCelsius(),
                    step.coolingSnapshot()
                            .map(cooling -> "%.1f W generated, %.1f W electrical, deficit %s".formatted(
                                    cooling.totalGeneratedHeatWatts(),
                                    cooling.totalElectricalPowerWatts(),
                                    cooling.hasCoolingDeficit()))
                            .orElse("absent"));
        }

        System.out.printf("recorded steps: %d%n", history.size());
        history.find(2L).ifPresent(step -> System.out.printf(
                "replayed tick 2 | zone inlet air %.3f C | alerts %d%n",
                step.coolingSnapshot().orElseThrow().zones().getFirst().inletAirTemperatureCelsius(),
                step.healthSnapshot().alertServerCount()));
    }
}
```

Output with the configuration above:

```text
tick 1 | simulated 60 s | IT 461.0 W | energy 0.007683 kWh | avg server 27.221 C | cooling 461.0 W generated, 520.0 W electrical, deficit false
tick 2 | simulated 120 s | IT 454.4 W | energy 0.015256 kWh | avg server 29.091 C | cooling 454.4 W generated, 520.0 W electrical, deficit false
tick 3 | simulated 180 s | IT 448.7 W | energy 0.022735 kWh | avg server 30.725 C | cooling 448.7 W generated, 520.0 W electrical, deficit false
recorded steps: 3
replayed tick 2 | zone inlet air 18.294 C | alerts 0
```

The same class, unchanged, also runs the coupled route when it is given
`data/config/rack-cooling-comparison.json` from the backend repository. That
configuration starts its room units disabled, so its cooling line reports
`0.0 W electrical` and a deficit.

The example does not draw anything and has no real-time behavior. It shows the
backend contract only; a UI adds the timer, the controls and the rendering.

## The two clocks

A consumer that animates the simulation has two independent clocks, and
confusing them is the most common integration mistake.

**The simulation clock** is `SimulationClock`, built from a `Duration`. It fixes
how much *simulated* time one step represents. `Duration.ofMinutes(1)` means that
every `engine.step()` advances the model by sixty simulated seconds, whatever
happens in real time. Both views of `cpz-sim-datacenter-ui` currently use one
simulated minute per step. The tick carries that value: `tick.deltaSeconds()` is
the simulated duration of the step, and `tick.elapsedSeconds()` the simulated
time accumulated since the start, which the snapshots repeat as
`elapsedSeconds()`.

**The real-time timer** belongs to the consumer and decides *when* to call
`engine.step()`. In the companion UI it is a `com.cpz.utils.time.Timer` whose
period comes from `simulation.timer.base-period-ms` divided by the selected
factor of `simulation.timer.speed-factors`. The draw loop polls it on every
frame:

```java
if (timer.pollPeriodPulse()) {
    SimulationTick tick = engine.step();
    DatacenterSimulationStepSnapshot step = recorder.record(tick);
    // repaint from step
}
```

Frames are not ticks. The frame rate only decides how often the timer is polled;
`pollPeriodPulse()` returns `true` at most once per call and restarts its window
from that moment, so a slow frame rate makes simulated time advance more slowly
in real time, and never runs two steps at once or skips one.

Three quantities are involved, each measured in its own unit. They are related
through the pipeline above, not interchangeable: more frames per second do not
shorten the timer period, and a shorter timer period does not change how much
simulated time a step covers.

| Quantity | Unit | Example |
| --- | --- | --- |
| Frame rate of the view | frames per second | the draw loop that calls `poll()` |
| Timer period, real | milliseconds | `simulation.timer.base-period-ms` divided by the speed factor |
| Tick duration and elapsed time, simulated | seconds | `tick.deltaSeconds()`, `tick.elapsedSeconds()` |

Pause and speed act on the real-time timer only:

- pausing stops the *pulse*, not the polling. In RUNTIME, `RuntimeView.draw()`
  calls `clock.poll()` on every frame whether or not the simulation is running;
  a stopped `RuntimeClock` simply never returns `true`, so no step happens and no
  simulated time passes. The simulated clock is not rewound and the recorded
  history is untouched;
- polling and pulses are not the same thing: the draw loop polls the timer on
  every frame, and the timer emits a pulse only on a poll that finds its period
  elapsed **and** the timer running. Polling more often than the period produces
  no extra pulse, and one pulse is one `engine.step()`;
- with sixty simulated seconds per tick and a base period of `1000 ms`, `x1` is
  nominally one pulse per real second: one tick, that is sixty simulated seconds,
  per real second;
- `x4` multiplies that base rate by four. The target period becomes
  `1000 / 4 = 250 ms`, so nominally four pulses and four ticks per real second,
  that is two hundred and forty simulated seconds per real second;
- those are nominal rates. The effective cadence also depends on how often the
  timer is actually polled and on how long each step takes: under four frames
  per second the `x4` target is unreachable, and an overshot period is not made
  up afterwards, because each emitted pulse restarts the window from that moment;
- the step itself is unaffected: changing the speed never changes
  `tick.deltaSeconds()`, which stays at the configured sixty simulated seconds,
  the energy integrated in a step, or the thermal result.

Label each of them with its own unit when displaying them: the draw rate in
frames per second, the timer period in real milliseconds, and the step duration
and elapsed time in simulated seconds. To change the simulated resolution, change
the `SimulationClock` duration before registering the composition, not the timer
period.

## Recording completed ticks

`DatacenterSimulationHistoryRecorder` captures a completed tick and appends it to
a `DatacenterSimulationHistory`. Call it after `engine.step()` has returned, once
per tick:

```java
SimulationTick tick = engine.step();
DatacenterSimulationStepSnapshot step = recorder.record(tick);
```

`record(...)` takes the energy, temperature, health and operational snapshots of
that tick, adds the cooling capture and, on the coupled route, the room thermal
capture, and returns one immutable `DatacenterSimulationStepSnapshot`. Reading a
step gives `tickIndex()`, `elapsedSeconds()`, `energySnapshot()`,
`temperatureSnapshot()`, `healthSnapshot()`, `coolingSnapshot()`,
`operationalSnapshot()` and `coupledThermalSnapshot()`.

Wire the captures from the composition rather than from parallel state:
`composition::coolingSnapshot` and `composition::coupledThermalSnapshot` return
the same instances the tick consumed, and are empty before the first step and
after `engine.reset()`. The overload with a
`HotAisleTemperatureHistoryRecorder` also maintains the per-aisle temperature
series; pass `Optional.empty()` when it is not needed.

The history is append-only and ordered by tick index:

- `size()`, `isEmpty()`, `snapshots()`, `latest()`, `latest(count)`,
  `find(tickIndex)` and `between(first, last)` read it;
- recording the same tick twice is rejected with
  `A snapshot for tickIndex already exists`, and so is a tick older than the
  latest recorded one, so drive it from one place only;
- it is unbounded and lives in memory. `engine.reset()` does not clear it;
  `recorder.clear()` does.

This is an in-memory series the consumer owns and queries through backend
classes. It is not persistence: nothing is written to disk or to a database, and
nothing is serialized. Storing or presenting the series — files, charts, export
formats, retention windows for long runs — is the application's responsibility.

## Coupled room and rack cooling

When `roomAirTemperature` is configured, the composition installs a
`CoupledRoomTemperatureSystem` instead of the plain thermal update, and that one
system owns both the thermal update and the cooling capture of the tick. No
extra wiring is required: `composition.coupledRoomSystem()`,
`composition.coupledThermalSnapshot()` and `composition.rackCoolingSystem()`
expose it, and the rack controls come from the last one. This supplies local rack
air, actual cooling and combined facility energy without UI physics.

Do not register the plain temperature update, a standalone room-air system or a
separate room cooling tick alongside it. The backend rejects the combination
rather than coordinating cooling twice.

A consumer that assembles the pipeline manually instead of using the composition
calls `CoupledRoomTemperatureSystemFactory`, passes the resulting system to the
coupled overload of `DatacenterInputPipelineFactory`, and feeds
`coupled::lastSnapshot` and `coupled::lastCoolingSnapshot` into the history
recorder. `roomAirTemperature` and that overload must match: supplying one
without the other is rejected.

See [Integrated Rack Cooling Examples](rack-cooling-examples.md) for the runner,
its six scenarios and the published results, and
[Temperature Model](temperature.md) for the thermal equations.

## Configurations without `cooling`

A definition with no `cooling` block cannot use the composition, but it still
runs through `DatacenterInputPipelineFactory`, which registers the input-side
systems for the configured mode. The consumer then adds the two closing systems
itself:

```text
DatacenterInputPipelineFactory input systems
-> ServerHealthSystem
-> EnergyConsumptionSystem
```

`DatacenterInputPipelineFactory` chooses the input systems from `dataInputMode`,
`powerInputGranularity` and `temperatureInputGranularity`, so a UI should not
duplicate that logic by always registering `WorkloadSystem`,
`PowerConsumptionSystem` and `TemperatureSystem`. In `TEMPERATURE_DRIVEN/AISLE`
the factory registers `RackTemperatureInputSystem` with a hot-aisle adapter, and
registering `TemperatureSystem` afterward as a simulatable would overwrite the
observed temperature.

The [README](../README.md#simulation-pipeline-and-snapshots) shows this route as
a partial fragment, using `data/config/demo-datacenter-medium.json`. Snapshot
providers and `DatacenterSimulationHistoryRecorder` work the same way here; the
cooling supplier is simply `Optional::empty`.

The JSON document may belong to a specific UI or client configuration. The UI
may own that file, but the backend is responsible for interpreting it,
validating it, building the runtime model, and executing the cooling behavior.
`cpz-sim-datacenter` must remain independent from any particular UI.

## Cooling Runtime Contract

When `cooling` is present in the JSON:

1. `CoolingConfigurationFactory.create(definition, datacenter)` validates the
   complete datacenter definition and returns `Optional<CoolingConfiguration>`.
2. `CoolingSystem` owns the mutable enabled state of units such as
   `SUPPLY-01` or `EXHAUST-01`.
3. The current server power becomes `ServerHeatLoad` values, which the system
   consumes to produce one immutable `CoolingSnapshot` per tick.
4. The UI consumes `CoolingSnapshot` as read-only output and issues backend
   commands such as `coolingSystem.setEnabled(code, enabled)`, `enable(code)`,
   `disable(code)` or `toggle(code)` when it needs to change operational state.
   `isEnabled(code)` reads the current state; `configuration()` lists the
   declared units and zones.

With [the composition](#one-composition-per-simulation), steps 1 and 2 happen
while `DatacenterSimulationComposition` is being constructed, before any system
is registered on the engine: the cooling configuration is validated and created
there, and the `CoolingSystem` that `composition.coolingSystem()` returns is
instantiated there too. A definition without `cooling` is rejected at that same
point, which is why a rejected configuration leaves the engine untouched.

Step 3 is what runs once per tick, and the stage that runs it depends on the
route:

- on the uncoupled route a cooling coordination stage runs after the
  authoritative input of the tick and immediately before the thermal update. It
  reads the current server power as heat loads, executes `CoolingSystem` for that
  tick, and installs the resulting snapshot as the thermal reference the
  temperature update then consumes;
- on `TEMPERATURE_DRIVEN` that same stage follows `RackTemperatureInputSystem`
  and precedes `ServerHealthSystem` and `EnergyConsumptionSystem`. There is no
  second thermal update: the observed temperature written by the input system is
  the temperature of the tick, and the installed reference is not consumed to
  recompute it;
- with the coupled room-air model there is no separate stage.
  `CoupledRoomTemperatureSystem` performs the thermal update and captures its own
  cooling inside that single stage.

Either way, the capture of the completed step is read back through
`composition.coolingSnapshot()`, which returns the instance that tick consumed
and is empty before the first step and after `engine.reset()`. Wired as
`composition::coolingSnapshot`, `DatacenterSimulationHistoryRecorder` stores that
same capture in the recorded step snapshot.

Only a consumer that does **not** register the composition runs step 3 itself,
once per tick, through `ServerHeatLoadProvider.createHeatLoads()` and
`CoolingSystem.tick(new CoolingTickInput(tick.index(), tick.deltaSeconds(),
heatLoads))`, or through `CoolingSnapshotCoordinator` with
`DatacenterCoolingTickInputProvider`. Place that call where the route puts it:
after the authoritative input and before the thermal update on the power-derived
routes, and after `RackTemperatureInputSystem` and before health and energy on
`TEMPERATURE_DRIVEN`, where no thermal update follows it. The coupled room-air
model needs none of this, because its single stage already captures its cooling.
These calls belong to the manual route alone: issuing them against a registered
composition would update cooling a second time within the same tick.

Dedicated rack equipment is controlled through
`composition.rackCoolingSystem()`, which offers the same
`isEnabled`/`setEnabled`/`toggle` operations plus `findUnitForRack(location)`
and `currentElectricalPowerWatts(...)`.

Useful cooling snapshot data for a client:

- `coolingSnapshot.tickIndex()`
- `coolingSnapshot.units()`
- `coolingSnapshot.zones()`
- `coolingSnapshot.totalGeneratedHeatWatts()`
- `coolingSnapshot.totalCoolingDeficitWatts()`
- `coolingSnapshot.hasCoolingDeficit()`
- `coolingSnapshot.totalElectricalPowerWatts()` and `ratedElectricalPowerWatts()`

Per-unit data:

- `unit.unitCode()`
- `unit.type()`
- `unit.enabled()`
- `unit.currentAirflowCubicMetersPerSecond()`
- `unit.currentCoolingPowerWatts()`

Per-zone data:

- `zone.zoneCode()`
- `zone.generatedHeatWatts()`
- `zone.availableCoolingCapacityWatts()`
- `zone.usedCoolingCapacityWatts()`
- `zone.coolingDeficitWatts()`
- `zone.supplyAirflowCubicMetersPerSecond()`
- `zone.exhaustAirflowCubicMetersPerSecond()`
- `zone.inletAirTemperatureCelsius()`
- `zone.exhaustAirTemperatureCelsius()`
- `zone.recirculationFraction()`

## Useful Contract for a UI

Physical rack layout:

- `datacenter.getRacks()`
- `rack.getCode()`
- `rack.getLocation()`
- `rack.getColumn()`
- `rack.getRow()`
- `rack.getSlotCount()`
- `rack.getSlotCodes()`
- `rack.hasSlot(slotCode)`
- `datacenter.findRack("C01", "R01")`
- `datacenter.getServers("C01", "R01")`
- `datacenter.getServer("C01", "R01", "S03")`

Static server metadata:

- `server.getRole()`

`Server#getRole()` is the backend source of truth for the server's primary
functional role and never returns `null` for servers built by
`DatacenterFactory`. The UI must not infer a role from the model, slot, power, or
status, and must not maintain a parallel role property.

The UI must get physical slots from each rack. It should compare those exact slot
codes with server locations from snapshots. Rack identity is `column + rackCode`;
server identity is `column + rackCode + slot`. It must not generate `U01`, `U02`,
... on its own when a rack uses explicit `slots`.

Example slot rendering:

```java
Rack rack = datacenter.findRack("C01", "R01").orElseThrow();

for (String slot : rack.getSlotCodes()) {
    Optional<Server> installed =
            datacenter.getServer("C01", "R01", slot);

    if (installed.isEmpty()) {
        // Empty physical slot
    }
}
```

High-level data:

- `energySnapshot.tickIndex()`
- `energySnapshot.elapsedSeconds()`
- `energySnapshot.totalItPowerWatts()`
- `energySnapshot.consumedEnergyWh()`
- `energySnapshot.consumedEnergyKWh()`
- `energySnapshot.serverCount()`

Per-server data:

- `server.serverCode()`
- `server.column()`
- `server.rackCode()`
- `server.slot()`
- `server.status()`
- `server.utilization()`
- `server.currentPowerWatts()`

Independent temperature data:

- `temperatureSnapshot.ambientTemperatureCelsius()`
- `temperatureSnapshot.averageTemperatureCelsius()`
- `temperatureSnapshot.maxTemperatureCelsius()`
- `server.temperatureCelsius()`

Independent health data:

- `healthSnapshot.alertServerCount()`
- `healthSnapshot.countByReason(reason)`
- `server.status()`
- `server.alertReasons()`
- `server.utilization()`
- `server.temperatureCelsius()`

The temperature and health snapshots are separate from the energy snapshot, so a
UI can consume each concern independently.

When an aggregate view is more convenient than the three separate ones,
`DatacenterOperationalSnapshotProvider` derives one
`DatacenterOperationalSnapshot` per tick, and
`DatacenterSimulationHistoryRecorder` already builds it for every recorded step:

- `tickIndex()`, `elapsedSeconds()`
- `currentItPowerWatts()`, `idleItPowerWatts()`, `maxItPowerWatts()`,
  `totalItUtilization()`
- `coolingPowerWatts()`, `totalFacilityPowerWatts()`, `pue()`,
  `consumedCoolingEnergyWh()`, `consumedFacilityEnergyWh()`
- `averageOnlineServerTemperatureCelsius()`, `hottestRackLocation()`,
  `hottestRackAverageTemperatureCelsius()`
- `roomAirTemperatureCelsius()`, `roomAirSnapshot()`, `roomCoolingSnapshot()`,
  `rackCoolingSnapshot()`, `facilityEnergySnapshot()`
- `rackCount()`, `columnCount()`, `serverGroupCount()`, `hasOnlineServers()`,
  `hasCoolingData()`, `hasFacilityPowerData()`, `hasPue()`

`averageOnlineServerTemperatureCelsius()` aggregates the representative internal
server values; it is not room air. Read room air with
`roomAirTemperatureCelsius()`, which is `NaN` when the optional room-air model is
absent. The constructor overload taking `ServerGroupDefinition` values adds
per-group aggregates, which the companion UI uses for hot aisles.

All per-server snapshot statuses read the server's current state. After the
pipeline above, this is the status calculated by `ServerHealthSystem` from
utilization and temperature for that tick. The UI should not treat the JSON
status as permanent or reproduce the threshold calculation itself.

Slot state should be represented as:

- declared slot without an installed server: empty slot
- installed server with `OFFLINE` status: server present but powered off or not operational

`OFFLINE` has priority over health evaluation: `ServerHealthSystem` never
changes it to `OK` or `ALERT`, and only clears its alert reasons. That is a
statement about health evaluation, not about availability. Thermal protection is
a different owner and can bring a `SHUTDOWN` server back to `OK` once its
recovery conditions hold, so a UI should not present `OFFLINE` as permanent; see
[Thermal protection](thermal-protection.md).

Snapshots contain installed servers only. Empty slots come from
`Rack.getSlotCodes()` combined with `Datacenter.getServer(...)`.

Do not model empty slots by adding `EMPTY` to `HardwareStatus`.

## Current Integration Limits

API and control flow:

- Preliminary API; it may change before the final `0.1.0`.
- No UI-specific events, listeners or callbacks. The consumer polls: it calls
  `engine.step()` and then reads the snapshots of that tick.
- No scheduling. The backend never advances itself; there is no thread and no
  timer inside it.

History and persistence:

- There *is* an in-memory step history: `DatacenterSimulationHistory`, filled by
  `DatacenterSimulationHistoryRecorder`. The consumer creates it, decides when to
  record, and owns its lifetime.
- It is unbounded and never evicts. `latest(count)` and `between(...)` are
  queries: they return an immutable copy of a window and leave every recorded
  entry in place, so reading a window does not bound growth. As long as steps
  keep being recorded, the history keeps growing.
- Managing that lifetime belongs to the consumer: call `recorder.clear()`, or
  `recorder.history().clear()`, when the series is no longer needed, keeping
  beforehand any window still in use, since the list a query returned stays valid
  after the clear; or stop recording; or give a new run its own
  `DatacenterSimulationHistory` and its own recorder. See
  [recording completed ticks](#recording-completed-ticks) for the difference
  between `engine.reset()`, which leaves the history intact, and
  `recorder.clear()`, which empties it.
- There is no persistence and no serialization layer. Nothing is written to disk
  or to a database, and the snapshot records carry no serialization annotations.
  Writing, exporting or charting the series belongs to the application.

Temperature:

- The per-server value is a representative internal device proxy. It is not rack
  inlet, cold-aisle or room-air temperature.
- Room air is simulated only when the optional `roomAirTemperature` block is
  configured, and it is a single well-mixed node.
- Local rack air is simulated only when `rackCooling` is configured, is also well
  mixed, and has no separate physical inlet and outlet.
- There is no direct rack-to-rack airflow; local rack nodes interact indirectly
  through the common room air.
- No calibration against real hardware; all thermal parameters are synthetic.

Cooling:

- Zone cooling is a simplified capacity, airflow and recirculation model, not a
  full room-level HVAC simulation.
- A cooling zone resolves from installed server locations and must contain at
  least one installed server; every unit's influence weights must sum to `1.0`.
- `TEMPERATURE_DRIVEN` is incompatible with the coupled room-air model.
- Rack inlet modeling, hot-aisle gradients, multiple sensors per aisle, humidity
  and modulating control are not implemented.
