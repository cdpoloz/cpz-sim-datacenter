package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.Server;
import com.cpz.sim.datacenter.workload.WorkloadSource;
import com.cpz.sim.foundation.time.SimulationTick;

import java.util.Objects;

/**
 * A workload source that reports its reads to an observer and changes nothing else.
 *
 * <p>It is built inside the backend, by {@link DatacenterSiteSessionFactory}, around the real source of
 * a room. The real source stays <b>private</b> to this decorator: it is never returned, exposed or
 * handed to the observer, which only learns the room and the tick.
 *
 * <h2>What it guarantees</h2>
 * <ul>
 *   <li>the observer is notified exactly once per read, before the real source is asked;</li>
 *   <li>if the observer returns normally, the real source is asked <b>exactly once</b> and its value is
 *       returned unaltered, so an observed room reads the same samples as an unobserved one;</li>
 *   <li>if the observer throws, that same exception propagates and the real source is not asked at all.
 *       Nothing is caught, converted or wrapped here.</li>
 * </ul>
 *
 * <p>{@link #reset()} is forwarded to the real source and is not reported: it is not a read.
 *
 * @author CPZ
 */
final class ObservedWorkloadSource implements WorkloadSource {

    private final RoomCode room;
    private final WorkloadSource delegate;
    private final WorkloadReadObserver observer;

    /**
     * Wraps the real source of a room.
     *
     * @param room identity reported with every read
     * @param delegate real source of the room, kept private
     * @param observer observer notified on every read
     *
     * @throws NullPointerException if any argument is {@code null}
     */
    ObservedWorkloadSource(RoomCode room, WorkloadSource delegate, WorkloadReadObserver observer) {
        this.room = Objects.requireNonNull(room, "room cannot be null");
        this.delegate = Objects.requireNonNull(delegate, "delegate cannot be null");
        this.observer = Objects.requireNonNull(observer, "observer cannot be null");
    }

    /**
     * Reports the read and returns exactly what the real source answers.
     *
     * @param server server being fed, passed straight to the real source and never to the observer
     * @param tick tick the room is standing on
     * @return the sample of the real source, unaltered
     *
     * @throws RuntimeException propagated unchanged from the observer, in which case the real source is
     *         not asked, or from the real source itself
     */
    @Override
    public double getUtilization(Server server, SimulationTick tick) {
        observer.onWorkloadRead(room, tick);
        return delegate.getUtilization(server, tick);
    }

    /** Forwards the reset to the real source; a reset is not a read and is not reported. */
    @Override
    public void reset() {
        delegate.reset();
    }
}
