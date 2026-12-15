# Per-model thermal protection

The optional `serverModels[].thermalProtection` block defines simulated equipment
protection. These settings belong to each reusable equipment model, independently
of the display/health alert thresholds. Installed servers referencing a model
inherit its complete profile; different models can use different profiles.

This is a simplified protection controller for the representative internal server
temperature. It does not simulate CPU junction sensors, frequency governors,
component-level failure, firmware, fan curves, or irreversible damage.

## JSON contract

Add the following object to a server model alongside its power and thermal
properties. Every field is explicit and mandatory when the object is present.
These values are illustrative scenario inputs, not manufacturer specifications.

```json
"thermalProtection": {
  "enabled": true,
  "throttleTemperatureCelsius": 90,
  "throttleRecoveryTemperatureCelsius": 85,
  "throttledMaxUtilization": 0.4,
  "shutdownTemperatureCelsius": 105,
  "restartTemperatureCelsius": 70,
  "minimumShutdownSeconds": 120,
  "restartPolicy": "MANUAL",
  "shutdownPowerWatts": 5
}
```

| Field | Meaning |
| --- | --- |
| `enabled` | Apply this profile; `false` retains the unprotected experiment. |
| `throttleTemperatureCelsius` | Enter THROTTLED at or above this temperature. |
| `throttleRecoveryTemperatureCelsius` | Leave THROTTLED at or below this lower temperature. |
| `throttledMaxUtilization` | Delivered utilization cap, a fraction in `[0, 1)`. |
| `shutdownTemperatureCelsius` | Enter SHUTDOWN at or above this temperature, taking priority over throttling. |
| `restartTemperatureCelsius` | Maximum temperature permitted for restart. |
| `minimumShutdownSeconds` | Minimum simulated time in SHUTDOWN before restart. |
| `restartPolicy` | `MANUAL` requires a request; `AUTOMATIC` retries when recovery conditions hold. |
| `shutdownPowerWatts` | Standby electrical power and generated heat while thermally shut down. |

Temperature values must be finite, with:

`restartTemperatureCelsius <= throttleRecoveryTemperatureCelsius < throttleTemperatureCelsius < shutdownTemperatureCelsius`

Off time and standby watts must be finite and non-negative. Standby power cannot
exceed the model's idle power. Unknown keys, missing fields, explicit nulls,
coerced string/boolean/numeric types and invalid enum values are rejected.
These requirements also apply to a present but disabled profile so enabling it
cannot reveal an incomplete configuration. Omitting the whole object preserves
legacy behavior and the old Java constructor signatures remain available.

For customer equipment, obtain thermal thresholds, recovery policy, standby
power and the intended sensor/temperature definition from its specifications or
measurements. A CPU Tjunction limit must not be assigned directly to a calibrated
representative-server model without establishing what that temperature means.
Use a separate model code where equipment requires a different protection profile.

## Availability, delivered load and effective power

A request is not an effective value. `Server` keeps the demand it was given,
`getRequestedUtilization()` and `getRequestedPowerWatts()`, separately from what
it actually delivers, `getUtilization()` and `getCurrentPowerWatts()`. The limits
below apply to the delivered value only: `applyPowerLimit()` caps or zeroes what
is delivered and leaves the stored request untouched.

Writing a new input is a different operation. `updatePowerConsumption()`
recomputes the request from the requested utilization, and
`setCurrentPowerWatts(...)` replaces it outright. Both then apply the limit. So
the request changes when an input system writes one, not when a limit is applied.

| Case | `HardwareStatus` | `getThermalProtectionState()` | Delivered utilization | Effective `getCurrentPowerWatts()` | Return to service |
| --- | --- | --- | --- | --- | --- |
| Declared slot with no installed server | — | — | — | — | Not a server: it has no state and appears in no snapshot |
| Installed and operating | `OK` or `ALERT` | `NORMAL` | the requested value | `min(requested, maxPowerWatts)` | — |
| Protection throttling | `OK` or `ALERT` | `THROTTLED` | `min(requested, throttledMaxUtilization)` | `min(requested, powerCapWatts)` | Leaves THROTTLED at or below `throttleRecoveryTemperatureCelsius` |
| Installed initially or manually offline | `OFFLINE` | `NORMAL` | `0` | `0 W` | Only an explicit `setStatus(...)`; never automatic |
| Thermal shutdown | `OFFLINE` | `SHUTDOWN` | `0` | `shutdownPowerWatts`, zero or positive | Temperature at or below `restartTemperatureCelsius`, off time at or above `minimumShutdownSeconds`, and `AUTOMATIC` or a queued request |

The last two rows both report `OFFLINE`. `HardwareStatus` alone cannot tell them
apart, which is why `getThermalProtectionState()` exists: an operator shutdown
keeps `NORMAL` and draws nothing, while a protection shutdown keeps `SHUTDOWN`
and draws its configured standby power. A consumer that needs the difference
reads the protection state, not the status.

What the stored request holds for an offline server therefore depends on the
mode, and only the delivered value is the same everywhere:

- `UTILIZATION_DRIVEN`: `WorkloadSystem` sets the requested utilization to zero,
  so `PowerConsumptionSystem` recomputes the requested power as the model's idle
  power, which may itself be zero;
- `POWER_DRIVEN`: `PowerInputSystem` writes a request of `0 W` for an offline
  server without calling its source, so the stored request is zero;
- `TEMPERATURE_DRIVEN`: `RackTemperatureInputSystem` likewise writes a request of
  `0 W` while the server is offline.

In all three the delivered value is `0 W` for an operator or initial shutdown and
`shutdownPowerWatts` while the server is thermally `SHUTDOWN`. In `THROTTLED` the
cap only limits: it never raises a demand that is already below the cap.

## Effective load and energy

NORMAL has no protection cap. In THROTTLED:

`powerCapWatts = idlePowerWatts + throttledMaxUtilization * (maxPowerWatts - idlePowerWatts)`

Utilization-driven power is computed from requested workload and capped at this
power limit; delivered utilization is capped at the configured fraction. The
limit never increases a lower demand. Repeated ticks apply a cap, not cumulative
multiplication. `Server.getRequestedUtilization()` and
`Server.getRequestedPowerWatts()` expose the demand separately from delivered
`getUtilization()` and `getCurrentPowerWatts()`.

A power-driven source supplies requested power before protection; the delivered
power is capped and utilization is inferred from that delivered value. This is
an active simulation of a protective actuator. Disable protection when replaying
measured power that must remain authoritative and unmodified; enabled protection
does not claim to reconstruct the real firmware's behavior from telemetry.

SHUTDOWN exposes `HardwareStatus.OFFLINE`, zero delivered utilization and the
configured standby power. Workload/power sources cannot re-energize it. Its
thermal mass continues exchanging heat with the room/rack air, including standby
heat, so cooling is not instantaneous. A hot environment can continue heating an
already shut-down machine; no temperature is clipped.

The same effective power is used by cooling loads, temperature integration,
energy accounting and snapshots. In the coupled model the protection decision
is held throughout a tick, preserving the existing energy ledger and solver.

## Pipeline and control resolution

`DatacenterInputPipelineFactory` automatically registers
`ServerThermalProtectionSystem` before the workload/power input systems whenever
an enabled profile exists in a power-derived mode. Hand-assembled pipelines must
register that system explicitly **before** workload, power, cooling, and thermal
integration, using the same `Datacenter` and `TemperatureSystem`.

The controller reads the last completed temperature at the start of each tick.
The tick start is `elapsedSeconds - deltaSeconds`; off-time uses simulated time.
A threshold crossed during integration is acted on at the next tick. This is a
sample-and-hold controller, not a sub-tick hardware interrupt. Choose sufficiently
short simulation ticks when studying protection transients; long ticks can
overshoot a threshold. Advancing only UI frames or pausing does not advance the
controller or its minimum-off timer.

In `TEMPERATURE_DRIVEN` the factory registers no separate controller;
`RackTemperatureInputSystem` evaluates the current observation itself, before
setting inferred power, keeps sampling protection-owned shutdowns, and never
changes the observed temperature. Thus a low reading can permit recovery, while a
high reading remains visible even after simulated shutdown. A server that is
already offline by operator command is skipped entirely: its source is not read
and its observed temperature is not written. The source is read once per rack and
shared by the servers of that rack, not once per server.

The two control points evaluate at different instants of the interval:
`ServerThermalProtectionSystem` at its start, `elapsedSeconds - deltaSeconds`,
and `RackTemperatureInputSystem` at its end, `tick.elapsedSeconds()`. That does
not shift recovery, because off time is measured within one route: the shutdown
instant is stamped by the same control point that later compares against it. With
uniform 60 s ticks, a shutdown decided on tick 1 and `minimumShutdownSeconds` of
120, the evaluation instants are 0/60/120 s on the first route and 60/120/180 s
on the second, and the elapsed off time is 0/60/120 s in both. Tick 3 is the
first eligible tick on either route.

Eligibility is not recovery. Reaching the minimum off time only removes that
condition; the observed or integrated temperature must also be at or below
`restartTemperatureCelsius`, and a `MANUAL` profile additionally needs a queued
`requestThermalRestart()`. This arithmetic holds for uniform tick durations;
variable durations, or observations that differ between the two routes, shift the
instants and must be worked out from the same two rules.

`TemperatureInputSystem` also evaluates its observed server temperatures, but no
factory registers it; it is available for a hand-assembled server-level
observation pipeline. These modes represent observed temperatures with
hypothetical protection effects on operational state; they do not predict the
temperature response of the real equipment to a simulated action.

## Restart and operator ownership

Automatic restart requires both sufficient cooling and the minimum off time.
Manual restart requires those conditions **and** a queued request:

```java
server.requestThermalRestart();
```

The request waits until all recovery conditions hold. Directly forcing
`setStatus(OK)` or `setStatus(ALERT)` while thermally shut down is rejected.
An explicit operator `setStatus(OFFLINE)` takes ownership of availability and
cancels automatic thermal restart. A server initially or manually offline is
never automatically powered on. A simulation reset clears protection state and
restores availability only for shutdowns owned by protection.

`Server.getThermalProtectionState()` and
`ServerHealthSnapshot.thermalProtectionState()` expose NORMAL, THROTTLED or
SHUTDOWN independently of `thermalAlertLevel()`. Existing health alert thresholds
and hysteresis are unchanged. Offline health clears its usual alert reasons;
consumers should use SHUTDOWN to distinguish thermal protection from a manually
offline server. No new `HardwareStatus` enum values are introduced.

## Reproducible example and checks

`data/config/thermal-protection-demo.json` is a complete synthetic configuration:
two protected servers in a room with no active cooling, manual restart and 5 W
standby per server. Load through `JsonDatacenterConfigLoader` and assemble with
`DatacenterFactory`, `CoupledRoomTemperatureSystemFactory` and
`DatacenterInputPipelineFactory`. Drive full workload with short ticks. Change
only `enabled` to `false` for an otherwise identical unprotected run.

`ThermalProtectionIntegrationTest` compares four simulated hours without cooling,
checks throttling and shutdown against the unprotected temperatures above 150 °C,
and verifies energy conservation and agreement with accumulated electricity.
It also checks legacy power-driven control and observed rack-temperature
recovery. `ServerThermalProtectionTest` covers manual/automatic recovery,
hysteresis, demand capping, repeated ticks, standby power and operator ownership.
`ThermalProtectionConfigTest` verifies strict JSON parsing, ranges, independent
profiles, factory propagation and backward compatibility.


## Numerical stability at installation scale

The coupled solver forms each substep's equations in temperature differences
relative to the current room air. It also compensates repeated additions of
small temperature increments to room/server state. This avoids cancellation
between large absolute stored energies when many servers exchange small amounts
of heat with a high-capacity room, including low-power and shutdown periods.

The energy-balance check and its original absolute/relative tolerances remain
active. An exception includes the tick, residual in joules, and tolerance to
make genuine inconsistencies diagnosable. `CoupledLargeFleetPrecisionTest`
exercises 1000 servers at zero or 5 W for a simulated day. The UI integration
test uses its complete JSON for two days without cooling, covering thermal
shutdown and the coupled energy ledger at installation scale.
