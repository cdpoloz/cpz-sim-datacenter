package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.history.DatacenterSimulationStepSnapshot;

/**
 * Where confirmed publications go to become durable.
 *
 * <p>{@link SiteArchiveWriter} is the one that writes files. The interface exists so the component
 * that owns the background thread can be driven against a sink whose timing a test controls,
 * without a sleep anywhere: a barrier in the sink is a barrier in the writer thread.
 *
 * <p>A sink is used by <b>one</b> thread at a time and is never asked to be thread-safe. It
 * receives only immutable values that a tick already confirmed.
 */
interface SiteArchiveSink extends AutoCloseable {

    /**
     * @return whether this sink writes anything at all
     */
    boolean enabled();

    /**
     * Takes one confirmed publication.
     *
     * @param snapshot the publication of a confirmed tick
     * @return what it wrote, if anything
     */
    SiteArchiveWriteResult offer(DatacenterSiteSnapshot snapshot);

    /**
     * Publishes whatever is still open, however short, and closes the sink. Doing it twice does
     * nothing twice.
     *
     * @return what the last publication wrote
     */
    SiteArchiveWriteResult closeAndFlush();

    /**
     * Asks again for whatever the device was owed, writing nothing.
     *
     * <p>A name that could not be pushed to the device is an obligation, not a lost cause: the
     * bytes are already there. Settling it needs no tick, no queue and no background thread, which
     * is exactly the state an archive is in after a close that could not finish, so this is the
     * one call that can still move a closed sink's durable point. It publishes nothing, so calling
     * it twice cannot write anything twice.
     *
     * <p>The default answers that there is nothing to settle, which is right for any sink that
     * does not hold obligations of its own.
     *
     * @return where the sink stands now, its durable prefix included
     */
    default SiteArchiveWriteResult retryDurability() {
        return SiteArchiveWriteResult.nothing();
    }

    @Override
    default void close() {
        closeAndFlush();
    }
}
