package com.cpz.sim.datacenter.config.validation;

import com.cpz.sim.datacenter.config.definition.CoolingConfigDefinition;
import com.cpz.sim.datacenter.config.definition.CoolingSystemOptionsDefinition;
import com.cpz.sim.datacenter.config.definition.CoolingZoneConfigDefinition;
import com.cpz.sim.datacenter.config.definition.CoolingZoneInfluenceConfigDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterLayoutDefinition;
import com.cpz.sim.datacenter.config.definition.ExhaustCoolingUnitConfigDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.config.definition.ServerModelDefinition;
import com.cpz.sim.datacenter.config.definition.SupplyCoolingUnitConfigDefinition;
import com.cpz.sim.datacenter.model.ServerRole;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Validation regression for two distinct physical positions whose
 * {@code column/rackCode/slot} text is identical.
 *
 * <p>{@code (A, B/C, D)} and {@code (A/B, C, D)} are different installed
 * positions. Slot and rack codes are opaque, so a slash is a legal character and
 * both render {@code A/B/C/D}. Duplicate detection and cooling-zone membership
 * must separate them.
 *
 * @author CPZ
 */
class ConfigValidationLocationCollisionTest {

    private final DatacenterConfigValidator validator = new DatacenterConfigValidator();

    private static final String FIRST_COLUMN = "A";
    private static final String FIRST_RACK = "B/C";
    private static final String SECOND_COLUMN = "A/B";
    private static final String SECOND_RACK = "C";
    private static final String SLOT = "D";
    private static final String SHARED_KEY = "A/B/C/D";

    private static final String FIRST_ZONE = "Z1";
    private static final String SECOND_ZONE = "Z2";

    // -------------------------------------------------------------------------
    // Premise
    // -------------------------------------------------------------------------

    @Test
    void twoDistinctPositionsShareTheSameSlashJoinedText() {
        assertAll(
                () -> assertNotEquals(FIRST_COLUMN, SECOND_COLUMN),
                () -> assertNotEquals(FIRST_RACK, SECOND_RACK),
                () -> assertEquals(SHARED_KEY, FIRST_COLUMN + "/" + FIRST_RACK + "/" + SLOT),
                () -> assertEquals(SHARED_KEY, SECOND_COLUMN + "/" + SECOND_RACK + "/" + SLOT)
        );
    }

    // -------------------------------------------------------------------------
    // 1. Duplicate detection in isolation, without cooling
    // -------------------------------------------------------------------------

    @Test
    void acceptsTwoDistinctPositionsWithoutCooling() {
        assertNoValidationErrors(definitionWithoutCooling(firstServer(), secondServer()));
    }

    @Test
    void acceptsTwoDistinctPositionsWithoutCoolingInReversedOrder() {
        assertNoValidationErrors(definitionWithoutCooling(secondServer(), firstServer()));
    }

    // -------------------------------------------------------------------------
    // 2. Cooling-zone membership, one zone per position
    // -------------------------------------------------------------------------

    @Test
    void acceptsOneCoolingZonePerDistinctPosition() {
        assertNoValidationErrors(definitionWithCooling(firstServer(), secondServer()));
    }

    @Test
    void acceptsOneCoolingZonePerDistinctPositionInReversedOrder() {
        assertNoValidationErrors(definitionWithCooling(secondServer(), firstServer()));
    }

    // -------------------------------------------------------------------------
    // Preserved rejections
    // -------------------------------------------------------------------------

    @Test
    void stillRejectsATrulyDuplicatedPhysicalPosition() {
        List<String> errors = validationErrors(definitionWithoutCooling(firstServer(), firstServer()));
        assertAll(
                () -> assertTrue(errors.contains("Duplicate server location: " + SHARED_KEY), errors.toString()),
                () -> assertEquals(1, errors.size(), errors.toString())
        );
    }

    @Test
    void stillRejectsOneServerBelongingToTwoCoolingZones() {
        CoolingZoneConfigDefinition overlapping =
                new CoolingZoneConfigDefinition(SECOND_ZONE, List.of(FIRST_COLUMN), List.of(FIRST_RACK));
        DatacenterDefinition definition = definition(
                layout(),
                List.of(firstServer()),
                cooling(List.of(zone(FIRST_ZONE, FIRST_COLUMN, FIRST_RACK), overlapping))
        );
        List<String> errors = validationErrors(definition);
        assertTrue(
                errors.contains("Server location " + SHARED_KEY
                        + " belongs to multiple cooling zones: " + FIRST_ZONE + " and " + SECOND_ZONE),
                errors.toString()
        );
    }

    @Test
    void stillRejectsACoolingZoneWithoutInstalledServers() {
        List<String> errors = validationErrors(definitionWithCooling(firstServer()));
        assertAll(
                () -> assertTrue(
                        errors.contains("Cooling zone " + SECOND_ZONE + " must contain at least one installed server"),
                        errors.toString()),
                () -> assertFalse(
                        errors.contains("Cooling zone " + FIRST_ZONE + " must contain at least one installed server"),
                        errors.toString())
        );
    }

    // -------------------------------------------------------------------------
    // Column inference and incomplete entries
    // -------------------------------------------------------------------------

    @Test
    void resolvesAnOmittedColumnFromAnUnambiguousRackCode() {
        // Both rack codes exist in exactly one column, so the two positions stay distinct.
        assertNoValidationErrors(definitionWithoutCooling(
                serverWithoutColumn(FIRST_RACK),
                serverWithoutColumn(SECOND_RACK)
        ));
    }

    @Test
    void stillRejectsAnOmittedColumnWhenTheRackCodeIsAmbiguous() {
        DatacenterDefinition definition = definition(
                new DatacenterLayoutDefinition(List.of(
                        new RackDefinition(FIRST_RACK, FIRST_COLUMN, "R01", List.of(SLOT)),
                        new RackDefinition(FIRST_RACK, SECOND_COLUMN, "R01", List.of(SLOT))
                )),
                List.of(serverWithoutColumn(FIRST_RACK)),
                null
        );
        List<String> errors = validationErrors(definition);
        assertTrue(
                errors.contains("Server at index 0 must define column because rack code "
                        + FIRST_RACK + " exists in multiple columns"),
                errors.toString()
        );
    }

    @Test
    void accumulatesSeveralInvalidEntriesWithoutFailingEarly() {
        // A rack without column still reaches the server checks through the legacy
        // rack-code path, so the location key must tolerate the incomplete entry.
        DatacenterDefinition definition = definition(
                new DatacenterLayoutDefinition(List.of(
                        new RackDefinition(FIRST_RACK, null, "R01", List.of(SLOT)),
                        new RackDefinition(SECOND_RACK, SECOND_COLUMN, "R01", List.of(SLOT))
                )),
                Arrays.asList(
                        serverWithoutColumn(FIRST_RACK),
                        new ServerDefinition(SECOND_COLUMN, SECOND_RACK, SLOT, "UNKNOWN-MODEL",
                                "OK", ServerRole.GENERAL_PURPOSE, -1.0f),
                        null
                ),
                cooling(List.of(zone(FIRST_ZONE, SECOND_COLUMN, SECOND_RACK)))
        );
        List<String> errors = validationErrors(definition);
        assertAll(
                () -> assertTrue(errors.contains("Rack at index 0 must have a non-blank column"), errors.toString()),
                () -> assertTrue(errors.contains("Server at index 1 references unknown modelCode: UNKNOWN-MODEL"), errors.toString()),
                () -> assertTrue(errors.contains("Server at index 1 must have finite workloadFactor >= 0"), errors.toString()),
                () -> assertTrue(errors.contains("Server at index 2 cannot be null"), errors.toString()),
                () -> assertFalse(errors.contains("Duplicate server location: " + SHARED_KEY), errors.toString())
        );
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private void assertNoValidationErrors(DatacenterDefinition definition) {
        assertEquals(List.of(), validationErrors(definition));
    }

    private List<String> validationErrors(DatacenterDefinition definition) {
        try {
            validator.validate(definition);
            return List.of();
        } catch (DatacenterConfigValidationException exception) {
            return List.of(exception.getMessage().split(Pattern.quote(System.lineSeparator())));
        }
    }

    private static DatacenterLayoutDefinition layout() {
        return new DatacenterLayoutDefinition(List.of(
                new RackDefinition(FIRST_RACK, FIRST_COLUMN, "R01", List.of(SLOT)),
                new RackDefinition(SECOND_RACK, SECOND_COLUMN, "R01", List.of(SLOT))
        ));
    }

    private static ServerDefinition firstServer() {
        return new ServerDefinition(FIRST_COLUMN, FIRST_RACK, SLOT, "SRV-DEMO-001",
                "OK", ServerRole.GENERAL_PURPOSE, 1.0f);
    }

    private static ServerDefinition secondServer() {
        return new ServerDefinition(SECOND_COLUMN, SECOND_RACK, SLOT, "SRV-DEMO-001",
                "OK", ServerRole.GENERAL_PURPOSE, 1.0f);
    }

    private static ServerDefinition serverWithoutColumn(String rackCode) {
        return new ServerDefinition(rackCode, SLOT, "SRV-DEMO-001", "OK", ServerRole.GENERAL_PURPOSE, 1.0f);
    }

    private static DatacenterDefinition definitionWithoutCooling(ServerDefinition... servers) {
        return definition(layout(), List.of(servers), null);
    }

    private static DatacenterDefinition definitionWithCooling(ServerDefinition... servers) {
        return definition(layout(), List.of(servers), cooling(List.of(
                zone(FIRST_ZONE, FIRST_COLUMN, FIRST_RACK),
                zone(SECOND_ZONE, SECOND_COLUMN, SECOND_RACK)
        )));
    }

    private static DatacenterDefinition definition(
            DatacenterLayoutDefinition layout,
            List<ServerDefinition> servers,
            CoolingConfigDefinition cooling
    ) {
        return new DatacenterDefinition(
                "F03d Collision Datacenter",
                layout,
                List.of(new ServerModelDefinition("SRV-DEMO-001", "CPZ", "Demo Server", 100.0f, 300.0f)),
                servers,
                null,
                null,
                cooling
        );
    }

    private static CoolingZoneConfigDefinition zone(String code, String column, String rackCode) {
        return new CoolingZoneConfigDefinition(code, List.of(column), List.of(rackCode));
    }

    private static CoolingConfigDefinition cooling(List<CoolingZoneConfigDefinition> zones) {
        List<CoolingZoneInfluenceConfigDefinition> influences = zones.stream()
                .map(zone -> new CoolingZoneInfluenceConfigDefinition(zone.code(), 1.0 / zones.size()))
                .toList();
        return new CoolingConfigDefinition(
                zones,
                List.of(new SupplyCoolingUnitConfigDefinition("SUPPLY-01", 8.0, 100_000.0, 18.0, influences, false)),
                List.of(new ExhaustCoolingUnitConfigDefinition("EXHAUST-01", 8.0, influences, false)),
                new CoolingSystemOptionsDefinition(1.204, 1005.0, 24.0, 0.95, 0.1, 1_000.0, 300)
        );
    }
}
