# Workloads

Workload represents the utilization of each server on a tick. Valid utilization is
within the `[0, 1]` range.

## WorkloadSource

`WorkloadSource` is a functional interface:

```java
float getUtilization(Server server, SimulationTick tick);
```

It also defines `reset()` with an empty default implementation.

`WorkloadSystem` calls `WorkloadSource` for each operational server and assigns the
result to `Server.setUtilization(...)`.

Special rule:

- If the server is `OFFLINE`, `WorkloadSystem` forces `utilization = 0.0f`.
- For `OFFLINE` servers, `WorkloadSystem` does not query the `WorkloadSource`.

## NoiseWorkloadSource

`NoiseWorkloadSource` adapts a `NoiseSource` from `cpz-utils` to `WorkloadSource`.
It receives:

- `NoiseSource noiseSource`
- `double speed`
- `float minUtilization`
- `float maxUtilization`

Example with `FractalNoise`:

```java
FractalNoise fractalNoise = new FractalNoise(
        new PerlinNoise(1234L),
        5,
        1.0f,
        2.0f,
        0.5f
);

WorkloadSource workload = new NoiseWorkloadSource(
        fractalNoise,
        0.001,
        0.2f,
        0.9f
);
```

The source uses simulated time (`tick.elapsedSeconds()`), speed, and a deterministic
offset derived from `server.getCode()` so different servers do not have exactly the
same curve.

Recommended use:

- Simulations with variable load.
- Time-varying demo scenarios.
- Reproducible loads using fixed seeds in the noise source.

## ScaledWorkloadSource

`ScaledWorkloadSource` wraps another `WorkloadSource` and multiplies its result by
a per-server factor.

```java
FractalNoise fractalNoise = new FractalNoise(
        new PerlinNoise(1234L),
        5,
        1.0f,
        2.0f,
        0.5f
);
WorkloadSource base = new NoiseWorkloadSource(fractalNoise, 0.001, 0.2f, 0.9f);
ServerWorkloadFactorProvider factors = server -> 1.5f;
WorkloadSource workload = new ScaledWorkloadSource(base, factors);
```

The result is clamped to `[0, 1]`:

```text
clamp(baseUtilization * factor, 0.0, 1.0)
```

## workloadFactor from JSON

JSON defines `workloadFactor` inside each `servers` entry. To use it:

```java
DatacenterDefinition definition = new JsonDatacenterConfigLoader().load(configPath);
Datacenter datacenter = new DatacenterFactory().create(definition);

FractalNoise fractalNoise = new FractalNoise(
        new PerlinNoise(1234L),
        5,
        1.0f,
        2.0f,
        0.5f
);
WorkloadSource base = new NoiseWorkloadSource(fractalNoise, 0.001, 0.2f, 0.9f);
ServerWorkloadFactorProvider factorProvider =
        new WorkloadFactorProviderFactory().create(definition);
WorkloadSource workload = new ScaledWorkloadSource(base, factorProvider);

WorkloadSystem workloadSystem = new WorkloadSystem(datacenter, workload);
```

`WorkloadFactorProviderFactory` indexes factors by `ServerLocation`, the triple
`column + rackCode + slot`, resolved with `ServerDefinitionLocationResolver`. A
definition that omits `column` is accepted only when its rack code exists in
exactly one column. Lookup uses `Server.getLocation()`, so every installed
position keeps its own factor even when two positions render the same
`ServerLocation.code()`, such as `(A, B-C, D)` and `(A-B, C, D)`, which both
print `A-B-C-D`. The slot portion is the exact opaque slot code declared by the
rack.

`MapServerWorkloadFactorProvider` keeps the older textual contract for callers
that already hold factors keyed by code. Two colliding positions share one entry
there, so prefer `ServerLocationWorkloadFactorProvider` whenever the physical
locations are known.

## OFFLINE and Power

In `UTILIZATION_DRIVEN`, the load and power of an `OFFLINE` server are resolved
in two steps:

1. `WorkloadSystem` assigns `0.0` utilization and does not call `WorkloadSource`.
   The source is skipped, not called and discarded.
2. `PowerConsumptionSystem` calls `Server.updatePowerConsumption()`. That
   recomputes the *requested* power from the zero requested utilization, which
   leaves it at the model's idle power, and then applies the availability rule to
   the *delivered* value: `0.0 W` for a server offline by operator or initial
   status, and `shutdownPowerWatts` while the server is thermally `SHUTDOWN`.

So an offline server does not necessarily draw nothing. A protection shutdown
with a positive `shutdownPowerWatts` keeps drawing that standby power, and that
value is what cooling, temperature integration, energy accounting and snapshots
all consume. `Server.getRequestedUtilization()` and
`Server.getRequestedPowerWatts()` expose the demand separately from the delivered
`getUtilization()` and `getCurrentPowerWatts()`. The complete state table is in
[Thermal protection](thermal-protection.md#availability-delivered-load-and-effective-power).

The idle request above is specific to this mode, because here the request is
recomputed from a zero requested utilization. The other modes reach the same
delivered values but write their request directly: `PowerInputSystem` writes
`0 W` for an offline server without calling its `ServerPowerInputSource`, and
`RackTemperatureInputSystem` also writes `0 W` while the server is offline,
skipping an operator-offline server entirely and still supplying the observation
to a thermally `SHUTDOWN` one, once per rack rather than once per server. See
[Architecture](architecture.md#data-input-modes).

To obtain coherent health evaluation and snapshots, register systems in this
causal order:

```text
WorkloadSystem
-> PowerConsumptionSystem
-> TemperatureSystem
-> ServerHealthSystem
-> EnergyConsumptionSystem
```

This ensures `ServerHealthSystem` evaluates the utilization generated for the
current tick.
