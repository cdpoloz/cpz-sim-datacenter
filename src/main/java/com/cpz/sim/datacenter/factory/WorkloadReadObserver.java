package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.foundation.time.SimulationTick;

/**
 * Watches the effective workload reads of the rooms of a site, by value only.
 *
 * <p>This is the single internal seam that lets code inside the package tell <b>which room executed
 * which tick</b>, and the only thing it ever receives are two immutable values: the identity of the
 * room and the tick it is standing on. It is given no {@code Datacenter}, no {@code Server}, no
 * session, engine, composition, source or delegate, and no live collection, so observing can never turn
 * into a way of reaching mutable simulation state.
 *
 * <p>An observer <b>watches</b>; it never takes part. It does not supply, replace or wrap the sources,
 * it does not produce samples and its return value is nothing: whatever a room reads is decided by the
 * real sources alone. Interrupting a run is the one effect it can have, by throwing, which is how a
 * caller inside the package can make a room fail in a controlled way.
 *
 * <h2>When and how it is called</h2>
 * <p>Notification is <b>synchronous</b>: it happens inside the read, on the thread that is advancing
 * the site, after the local clock of the room has already moved and while its systems are running.
 * There is exactly one notification per effective read, before the real source is asked for the sample.
 * It is <b>not reentrant</b>: an implementation must not advance a site, a room or a clock from inside
 * it, and nothing here is synchronized, matching the single-threaded use of a coordinator.
 *
 * <p>An observer is <b>not part of the configuration of a site</b>. The definition, the time step and
 * the seed policy remain the whole basis from which the real sources are rebuilt; observing changes
 * neither the sources, nor the seeds, nor the samples. A site assembled without one carries no
 * observation at all, and pays nothing per sample.
 *
 * @author CPZ
 */
@FunctionalInterface
interface WorkloadReadObserver {

    /**
     * Reports one effective workload read of a room.
     *
     * @param room identity of the room being read
     * @param tick tick the room is standing on, already advanced by its own clock
     */
    void onWorkloadRead(RoomCode room, SimulationTick tick);
}
