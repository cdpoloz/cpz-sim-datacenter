package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.dataset.ServerDatasetReplay;
import com.cpz.sim.datacenter.input.DatacenterDataInputMode;
import com.cpz.sim.datacenter.model.RoomCode;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * One room's workbook, imported, checked and ready to be read from.
 *
 * <p>Everything here is a value. The observations are the immutable {@link CustomerDataset} the
 * importer parsed, with its metadata, its coordinates and its provenance exactly as the file
 * carried them; the selection is the stateless {@link ServerDatasetReplay} built over them. Neither
 * holds a file, a handle or a position, so the file this came from may be moved or deleted
 * afterwards and the run goes on reading the same observations.
 *
 * <h2>The digest</h2>
 * <p>{@code sha256} is the digest of the bytes that were parsed. The importer reads the file once,
 * digests that read, parses, and then requires the file to still hold those same bytes; an import
 * whose file changed underneath it fails rather than recording a digest of something else. See
 * {@link SiteDatasetImporter}.
 *
 * @param room the room these observations belong to
 * @param workbook the file they were read from, kept for the record and never reopened
 * @param binding the link the run declared and this workbook satisfied
 * @param mode the effective mode, which decides the authoritative metric
 * @param maximumHold how long one observation of this room stays usable, exclusive
 * @param sha256 the lowercase hexadecimal digest of the bytes that were parsed
 * @param dataset the imported observations, whole and unmodified
 * @param replay the bounded sample-and-hold selection over those observations
 *
 * @author CPZ
 */
record RoomDatasetImport(
        RoomCode room,
        Path workbook,
        RoomDatasetBinding binding,
        DatacenterDataInputMode mode,
        Duration maximumHold,
        String sha256,
        CustomerDataset dataset,
        ServerDatasetReplay replay
) {

    /**
     * @throws NullPointerException if any component is {@code null}
     * @throws IllegalArgumentException if {@code sha256} is not 64 hexadecimal characters
     */
    RoomDatasetImport {
        Objects.requireNonNull(room, "room cannot be null");
        Objects.requireNonNull(workbook, "workbook cannot be null");
        Objects.requireNonNull(binding, "binding cannot be null");
        Objects.requireNonNull(mode, "mode cannot be null");
        Objects.requireNonNull(maximumHold, "maximumHold cannot be null");
        Objects.requireNonNull(sha256, "sha256 cannot be null");
        Objects.requireNonNull(dataset, "dataset cannot be null");
        Objects.requireNonNull(replay, "replay cannot be null");
        if (!sha256.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("sha256 must be 64 lowercase hexadecimal characters");
    }

    /**
     * The field of {@code ServerSamples} this room's mode replays.
     *
     * @return {@code utilizationFraction} or {@code electricalPowerWatts}
     */
    String authoritativeMetric() {
        return mode == DatacenterDataInputMode.POWER_DRIVEN
                ? "electricalPowerWatts" : "utilizationFraction";
    }

    /**
     * The earliest observed instant of this workbook.
     *
     * @return the origin of the imported series
     */
    Instant datasetOrigin() {
        return replay.origin();
    }

    /**
     * How many server observations were imported.
     *
     * @return the number of {@code ServerSamples} rows
     */
    int serverSampleCount() {
        return dataset.rows("ServerSamples").size();
    }

    /**
     * The identity the workbook itself carries, as opposed to the one the run declared.
     *
     * <p>{@link #binding()} is what the operator said the file would be; this is what the file
     * says it is, after validation found the two compatible. They agree on every field the run
     * declared, by construction, and they differ where the run declared nothing: a run that left
     * {@code partId} unstated still imported a workbook that has one, and this is where that value
     * is.
     *
     * @param field one of the metadata names of the {@code Dataset} sheet
     * @return its value, when the workbook declared one as text
     */
    Optional<String> metadataText(String field) {
        Objects.requireNonNull(field, "field cannot be null");
        return dataset.metadata().get(field) instanceof String text ? Optional.of(text)
                : Optional.empty();
    }

    /**
     * The {@code datasetId} the workbook carries.
     *
     * @return the identity validated against the declared link
     */
    Optional<String> datasetIdInWorkbook() {
        return metadataText("datasetId");
    }
}
