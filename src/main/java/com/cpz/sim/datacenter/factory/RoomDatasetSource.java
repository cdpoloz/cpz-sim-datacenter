package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.input.DatacenterDataInputMode;

/**
 * Where one room of a site takes its server inputs from, and under which effective mode.
 *
 * <p>Two kinds, and the kind is <b>declared</b>, never deduced. A run that names a workbook which
 * does not exist is a run with a missing file, not a run that falls back to the generator: an
 * invalid input never activates an alternative source. That is why this is a sealed pair rather
 * than one record whose {@code null} workbook would have to mean something.
 *
 * <h2>The effective mode</h2>
 * <p>Every case carries the mode the room will actually run with. It may differ from the one its
 * JSON declares, and then it is this one that applies, in an effective copy of the definition the
 * plan builds; the declaration itself is never modified. The mode is all that is overridden:
 * {@link com.cpz.sim.datacenter.input.PowerInputGranularity} and
 * {@link com.cpz.sim.datacenter.input.TemperatureInputGranularity} stay exactly as the room
 * declares them, so a {@code RACK} granularity is never quietly turned into {@code SERVER} to make
 * a replay fit. A {@code POWER_DRIVEN} replay over a room that declares {@code RACK} power is
 * rejected instead; see {@link SiteDatasetPlan#effectiveSite}.
 *
 * <h2>What replay admits</h2>
 * <p>{@link ReplayRoomSource} is replay of {@code ServerSamples} and of nothing else, so it admits
 * {@code UTILIZATION_DRIVEN} and {@code POWER_DRIVEN} only. Thermal replay is refused at the point
 * the run is written, rather than later when a source is asked for a value.
 * {@link SyntheticRoomSource} admits all three modes, because the generated sources already cover
 * them.
 *
 * <h2>Why the two cases are separate files</h2>
 * <p>A record nested in an interface is implicitly {@code public}, which would put two new public
 * class files into the artifact for something that is internal to this package. Declared beside
 * this interface instead, both stay package-private and the published surface does not move.
 *
 * @author CPZ
 */
sealed interface RoomDatasetSource permits SyntheticRoomSource, ReplayRoomSource {

    /**
     * The mode this room will actually run with.
     *
     * @return the effective input mode, never {@code null}
     */
    DatacenterDataInputMode mode();

    /**
     * Whether this room is driven by a recorded workbook.
     *
     * @return {@code true} for {@link ReplayRoomSource}, {@code false} for
     *         {@link SyntheticRoomSource}
     */
    boolean isReplay();
}
