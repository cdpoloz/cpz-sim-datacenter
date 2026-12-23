# Operational snapshots

## Independent room-air snapshots

`DatacenterOperationalSnapshot.roomAirSnapshot()` is optional and distinct from
the online-server temperature aggregate. `roomAirTemperatureCelsius()` returns
the simulated air value or NaN when unavailable. `roomTemperatureCelsius()` and
`averageOnlineServerTemperatureCelsius()` retain their legacy server-average meaning.
All original constructors remain available without an air snapshot.

The operational provider overload accepts optional cooling and room-air snapshots;
the air capture must match the energy/temperature/health tick and elapsed seconds.
The history recorder's extended constructor accepts an additional coupled thermal
supplier. Complete step snapshots retain its immutable energy ledger through
`coupledThermalSnapshot()`, as well as air in the operational snapshot. Missing air
is never substituted with ambient input or server temperature. Clearing history
and resetting the engine before replay removes old thermal and cooling captures.

`DatacenterOperationalSnapshotProvider` combines energy, temperature and
health snapshots captured for the same completed tick. It exposes immutable
aggregates for racks, columns, the complete datacenter and optional
application-defined server groups.

## Room and ambient temperatures

`TemperatureSnapshot.ambientTemperatureCelsius` is the configured ambient
reference used by the thermal model. It is not the operational room value when
servers are online.

`DatacenterOperationalSnapshot.roomTemperatureCelsius` is the dynamic,
online-server-weighted average for the whole datacenter. It is calculated from
each rack's `averageOnlineTemperatureCelsius` multiplied by its
`onlineServerCount`; offline servers do not contribute. When no server is
online, it falls back to the configured ambient temperature so the snapshot
keeps its finite-value invariant.

`RackOperationalSnapshot.representativeTemperatureCelsius` remains a separate
visualization value: it equals the rack's online average when available and
falls back to ambient for an empty or fully offline rack.

## Application-defined server groups

The backend intentionally does not assign physical meaning to server groups.
A consumer can use them to represent hot aisles, zones, clusters or other
stable selections without adding UI layout concepts to the simulation model.

Define groups once, after the datacenter topology has been loaded:

```java
ServerGroupDefinition hotAisle = new ServerGroupDefinition(
        "HA01",
        Set.of(
                new ServerLocation("C01", "R01", "S01"),
                new ServerLocation("C01", "R01", "S02")
        )
);

DatacenterOperationalSnapshotProvider provider =
        new DatacenterOperationalSnapshotProvider(
                datacenter,
                List.of(hotAisle)
        );
```

Every location must identify an installed server in the datacenter. Group
codes must be unique. Groups may overlap and may be empty.

For every completed tick, use the same provider as usual:

```java
DatacenterOperationalSnapshot snapshot = provider.snapshot(
        energySnapshot,
        temperatureSnapshot,
        healthSnapshot
);

ServerGroupOperationalSnapshot aisle =
        snapshot.getServerGroup("HA01");
```

Temperature and utilization averages include online servers only. Maximum
temperature includes every installed server in the group and exposes its exact
location. When a group has no online servers, its online averages are `NaN`.
When it has no installed servers, its maximum is `NaN` and its maximum location
is empty.

Rack snapshots expose two temperature metrics with different contracts:
`averageOnlineTemperatureCelsius` is the real average temperature of online
servers only and remains `NaN` when a rack has no online servers.
`representativeTemperatureCelsius` is a finite rack temperature intended for
spatial or aggregate visualization. It matches the online average when the
rack has online servers, and falls back to the snapshot
`ambientTemperatureCelsius` when the rack is empty or all installed servers are
offline. Rack thermal gradients in the UI should use
`representativeTemperatureCelsius` to avoid gaps for racks without online
servers.

The one-argument provider constructor remains available and produces no group
aggregates.

## Hot-aisle temperature history

`HotAisleTemperatureHistoryRecorder` records an in-memory series after
each operational snapshot has been captured. It groups racks through the same
`Function<RackLocation, String>` used to resolve hot-aisle codes; applications
can therefore use `StandardHotAisleCodeResolver` or
`ConfiguredHotAisleCodeResolver` for `layout.hotAisles`.

Each `HotAisleTemperatureSample` contains the hot-aisle code, tick index, and
average temperature. The average is weighted by the online-server count of each
rack. Racks without online servers do not contribute, and an aisle without valid
temperature data receives no sample. Every valid sample is retained for the
lifetime of the history instance; there is no maximum window or FIFO eviction.

Pass the recorder to the extended `DatacenterSimulationHistoryRecorder`
constructor. Its `record(tick)` call captures the operational snapshot and then
updates the hot-aisle series automatically:

```java
HotAisleTemperatureHistoryRecorder hotAisleHistory =
        new HotAisleTemperatureHistoryRecorder(
                new ConfiguredHotAisleCodeResolver(definition.layout().hotAisles())
        );

DatacenterSimulationHistoryRecorder recorder =
        new DatacenterSimulationHistoryRecorder(
                energySnapshots,
                temperatureSnapshots,
                healthSnapshots,
                operationalSnapshots,
                Optional::empty,
                new DatacenterSimulationHistory(),
                hotAisleHistory
        );

List<HotAisleTemperatureSample> series =
        hotAisleHistory.history().samples("HA02");
```

This history is keyed by the bare aisle code and the bare tick index, which is enough
for one room and not for a site, where two rooms may both declare `HA01` and advance the
same tick. A multi-room site keeps its own series, keyed by the pair, and leaves this one
exactly as it is: see [Multi-room site history](site-history.md).

`samples(code)` returns an immutable list in ascending tick order and returns an
empty list for an unknown aisle or one with no samples. The history remains in
memory for the lifetime of the simulation instance and is not long-term
persistence. Creating a new recorder creates an empty history, and
`DatacenterSimulationHistoryRecorder.clear()` clears its attached hot-aisle
history as well. Consumers such as the UI should choose how many of the retained
samples to present based on available display space.


## Dedicated rack cooling and facility energy (stage 6)

`DatacenterOperationalSnapshot` has optional `rackCoolingSnapshot` and
`facilityEnergySnapshot` captures. Local rack air is independent of representative
internal server averages: existing rack/column/server-group averages retain their
meaning. Query the rack capture by exact `RackLocation` to read local air and
actual refrigeration rates.

The extended provider overload accepts room cooling, room air, rack cooling and
facility electricity captures. It verifies capture time and topology, rejects
room/rack duplicate unit codes, and calculates combined cooling electrical power,
facility power and PUE. Legacy overloads and constructors remain available.

`DatacenterSimulationHistoryRecorder` passes both new captures automatically when
configured with the coupled thermal snapshot supplier. Each historical step has
`rackCoolingSnapshot()` and `facilityEnergySnapshot()` convenience accessors.
Old steps and captures are immutable after unit commands or simulation updates.
`hasCoolingSnapshot()` retains its room-only meaning; use `hasRackCoolingSnapshot()`
or `hasAnyCoolingSnapshot()` when checking the new rack data.

Facility cumulative Wh and energy PUE come from the coupled simulation owner,
not by summing history rows. History may skip ticks or be cleared without losing
or changing those counters. Reset the coupled thermal owner and separate IT
energy system together; incoherent IT cumulative energy is rejected. For details
see [stage 6](temperature.md#rack-snapshots-and-facility-electricity-stage-6).
