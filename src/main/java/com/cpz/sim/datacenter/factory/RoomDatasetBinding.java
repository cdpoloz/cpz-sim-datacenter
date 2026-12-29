package com.cpz.sim.datacenter.factory;

import java.util.Objects;
import java.util.Optional;

/**
 * The exchange link a run declares between one room and the dataset it replays.
 *
 * <p>The backend configuration carries no dataset identity of its own, so the link is
 * <b>declared</b>, exactly as {@link com.cpz.sim.datacenter.dataset.DatasetBinding} is for a single
 * room. What this adds is the direction of the check: these are the values the operator states the
 * workbook <em>must</em> carry, written down before the workbook is opened and independently of it.
 * Reading {@code datasetId} out of the workbook and then comparing it with itself would check
 * nothing, so nothing here is ever filled in from the file it is meant to validate.
 *
 * <p>The room code is not a component: a binding only has meaning inside a
 * {@link SiteDatasetPlan}, which keys it by the room it belongs to. Values are opaque and are kept
 * exactly as supplied - no trimming, no case folding and no format imposed - because the dataset
 * metadata they are compared against is kept that way too.
 *
 * @param datasetId the {@code datasetId} the workbook must declare
 * @param configurationId the {@code configurationId} of the exchange
 * @param configurationVersion the {@code configurationVersion} of the exchange
 * @param declaredPartId the {@code partId} the workbook must declare, or {@code null} to leave that
 *        one metadata field unchecked; read through {@link #partId()}
 *
 * @author CPZ
 */
record RoomDatasetBinding(
        String datasetId,
        String configurationId,
        String configurationVersion,
        String declaredPartId
) {

    /**
     * Checks that the three required identifiers are present and non-blank.
     *
     * @throws NullPointerException if a required identifier is {@code null}
     * @throws IllegalArgumentException if a required identifier is blank, or if
     *         {@code declaredPartId} is present but blank
     */
    RoomDatasetBinding {
        Objects.requireNonNull(datasetId, "datasetId cannot be null");
        Objects.requireNonNull(configurationId, "configurationId cannot be null");
        Objects.requireNonNull(configurationVersion, "configurationVersion cannot be null");
        if (datasetId.isBlank()) throw new IllegalArgumentException("datasetId cannot be blank");
        if (configurationId.isBlank())
            throw new IllegalArgumentException("configurationId cannot be blank");
        if (configurationVersion.isBlank())
            throw new IllegalArgumentException("configurationVersion cannot be blank");
        if (declaredPartId != null && declaredPartId.isBlank())
            throw new IllegalArgumentException("declaredPartId cannot be blank when it is declared");
    }

    /**
     * Declares a link that leaves {@code partId} unchecked.
     *
     * @param datasetId the {@code datasetId} the workbook must declare
     * @param configurationId the {@code configurationId} of the exchange
     * @param configurationVersion the {@code configurationVersion} of the exchange
     */
    RoomDatasetBinding(String datasetId, String configurationId, String configurationVersion) {
        this(datasetId, configurationId, configurationVersion, null);
    }

    /**
     * The part the workbook must declare, when the run states one.
     *
     * @return the declared part, or empty when that field is not part of this link
     */
    Optional<String> partId() {
        return Optional.ofNullable(declaredPartId);
    }
}
