package com.cpz.sim.datacenter.factory;

import java.util.Objects;

/**
 * Thrown when a targeted request is refused before anything of the site is touched.
 *
 * <p>It carries the whole diagnosis as a value, {@link #rejection()}, and its message is a rendering
 * of that value for a person. Code reads the components; nothing has to be parsed out of the text.
 *
 * <h2>It is a refusal, not a failure</h2>
 * <p>Catching it means the request was invalid and <b>nothing happened</b>: no unit changed state, no
 * server changed availability, no tick moved, no capture was taken, no publication was replaced and
 * no history was recorded. The site stays in the state it was in and goes on accepting work, so the
 * caller may correct the request and ask again. It never puts a site into {@code FAILED} and never
 * requires a restart. A failure that happens once execution has begun is a different thing and
 * carries {@link SiteOperationFailure} instead.
 *
 * <h2>Why it is an {@link IllegalStateException}</h2>
 * <p>Refusing a call because the site is failed, closed or busy is the same kind of answer that
 * advancing and restarting already give, and they give it as an {@code IllegalStateException}. Making
 * this exception one of those keeps a single vocabulary for "this site will not do that now", and a
 * caller that only wants the structured reason catches this type instead.
 *
 * @author CPZ
 */
final class SiteOperationRejectedException extends IllegalStateException {

    private final transient SiteOperationRejection rejection;

    /**
     * Creates the exception of a refused request.
     *
     * @param rejection immutable diagnosis of the request
     *
     * @throws NullPointerException if {@code rejection} is {@code null}
     */
    SiteOperationRejectedException(SiteOperationRejection rejection) {
        super(Objects.requireNonNull(rejection, "rejection cannot be null").describe());
        this.rejection = rejection;
    }

    /**
     * Returns the diagnosis of the request that was refused.
     *
     * @return the immutable diagnosis
     */
    SiteOperationRejection rejection() {
        return rejection;
    }
}
