package com.cpz.sim.datacenter.system;

import com.cpz.sim.datacenter.model.ServerLocation;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Resolves the textual server code produced by {@link ServerLocation#code()}
 * back to the physical location that produced it.
 *
 * <p>The code is a presentation value built as
 * {@code column + "-" + rackCode + "-" + slot}. Because every component is an
 * opaque, hyphen-tolerant identifier, two different physical positions can
 * render the same text, for example {@code (A, B-C, D)} and {@code (A-B, C, D)}.
 * Such a code is ambiguous: it cannot identify a single installed server, so it
 * is rejected instead of being resolved to an arbitrary candidate.
 *
 * <p>This index is an internal lookup aid for state stores keyed by
 * {@link ServerLocation}. It is rebuilt whenever its owner rebuilds its states,
 * so it never outlives a reset.
 *
 * @author CPZ
 */
final class ServerCodeIndex {

    private final Map<String, ServerLocation> locationsByCode = new HashMap<>();
    private final Set<String> ambiguousCodes = new HashSet<>();

    /**
     * Registers one installed location. Registering an equal location twice is
     * idempotent; registering a different location that renders the same code
     * marks that code as ambiguous.
     */
    void add(ServerLocation location) {
        Objects.requireNonNull(location, "location must not be null.");
        String code = location.code();
        ServerLocation previous = locationsByCode.putIfAbsent(code, location);
        if (previous != null && !previous.equals(location)) ambiguousCodes.add(code);
    }

    /**
     * Removes every registered location.
     */
    void clear() {
        locationsByCode.clear();
        ambiguousCodes.clear();
    }

    /**
     * Resolves a server code to its unique location.
     *
     * @param serverCode non-blank server code
     * @return the location that renders {@code serverCode}, or {@code null} when no
     *         registered location does
     * @throws IllegalArgumentException if more than one registered location
     *         renders {@code serverCode}
     */
    ServerLocation resolve(String serverCode) {
        Objects.requireNonNull(serverCode, "serverCode must not be null.");
        if (ambiguousCodes.contains(serverCode))
            throw new IllegalArgumentException("Ambiguous server code: " + serverCode
                    + ". More than one installed server location produces this code; use the ServerLocation-based accessor instead.");
        return locationsByCode.get(serverCode);
    }
}
