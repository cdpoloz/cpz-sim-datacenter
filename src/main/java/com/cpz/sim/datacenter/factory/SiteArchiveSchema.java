package com.cpz.sim.datacenter.factory;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The shape of one archived unit: its sections, their columns, and how a value becomes text.
 *
 * <h2>Version</h2>
 * <p>{@link #VERSION} is the version of <b>this</b> format and is written as the first line of
 * every unit. A reader refuses a version it does not know rather than guessing at columns. It is
 * not the version of the audited schema of MS06a.1, which was an experiment: the columns below are
 * close to it on purpose, so the two can be compared, but this one is the contract.
 *
 * <h2>Sections</h2>
 * <p>A unit is one run, one room and one period. It opens with what does not change during the run
 * and narrows down from there:
 * <ol>
 *   <li>{@link Section#RUN} - the run itself: its id, the site, the step, the period length and
 *       <b>the seed this room was built from</b>, so a unit says how to reproduce what it
 *       contains. Nothing here names a file: a scenario does not have to come from one;</li>
 *   <li>{@link Section#META} - the unit: which period, which ticks it really covers, and how many
 *       rows each section carries, so a truncated file is caught by counting;</li>
 *   <li>{@link Section#ROOM_TICK} - one row per tick, the room as a whole;</li>
 *   <li>{@link Section#RACK_TICK} - one row per rack per tick;</li>
 *   <li>{@link Section#SERVER_TICK} - one row per server per tick, with its status, its alerts,
 *       its utilization, its three powers and its own temperature;</li>
 *   <li>{@link Section#COOLING_UNIT_TICK} - one row per cooling unit per tick, room units and rack
 *       units together, told apart by {@code kind};</li>
 *   <li>{@link Section#COOLING_ZONE_TICK} - one row per cooling zone per tick.</li>
 * </ol>
 *
 * <h2>Text</h2>
 * <table border="1">
 *   <caption>How a value is written and read back</caption>
 *   <tr><th>Kind</th><th>Written as</th><th>Read back as</th></tr>
 *   <tr><td>Encoding</td><td>UTF-8, no byte-order mark</td><td>UTF-8</td></tr>
 *   <tr><td>Line end</td><td>a single {@code \n}</td><td>{@code \n}, and a trailing {@code \r} is
 *       part of the field only when the field was quoted</td></tr>
 *   <tr><td>Separator</td><td>{@code ,}</td><td>{@code ,}</td></tr>
 *   <tr><td>Text with {@code ,}, {@code "}, {@code \n} or {@code \r}</td><td>wrapped in
 *       {@code "}, inner {@code "} doubled</td><td>exactly what it was</td></tr>
 *   <tr><td>{@code DOUBLE}</td><td>{@link Double#toString(double)}, the shortest text that reads
 *       back to the same bits</td><td>the same {@code double}, bit for bit, including
 *       {@code NaN}, the infinities and {@code -0.0}</td></tr>
 *   <tr><td>A list</td><td>its elements joined with {@code ;}, the whole field quoted when it
 *       needs it</td><td>the same elements, in the same order; an empty field is the empty
 *       list</td></tr>
 *   <tr><td>Absence on a {@code nullable} column</td><td>an empty field</td><td>absent</td></tr>
 *   <tr><td>The empty string on a required {@code STRING} column</td><td>an empty field</td>
 *       <td>the empty string</td></tr>
 * </table>
 *
 * <h2>Nothing between the delimiters is not one answer, it is two</h2>
 * <p>An empty field means <b>absence</b> on a nullable column and <b>the empty string</b> on a
 * required one. The schema decides, not the text, which costs no extra bytes and keeps a server
 * with no alert - whose {@code alert_reasons} really is the empty string - from coming back as a
 * server whose alerts are unknown. This is sound only while no nullable {@code STRING} column can
 * legitimately hold {@code ""}; no column below can, and a later one must not without changing
 * this rule first.
 *
 * <h2>Zero, absence and NaN are three different things</h2>
 * <p>A {@code double} the model publishes as {@code NaN} is written {@code NaN} and read back as
 * {@code NaN}: in this model that is how a number says "not known", and it survives the round
 * trip. A real {@code 0.0} is written {@code 0.0}. An empty field on a {@code DOUBLE} column is
 * neither: it is the absence of the whole optional block that column belongs to, which the
 * {@code *_present} flags announce.
 */
final class SiteArchiveSchema {

    /** The version of this format, written as the first line of every unit. */
    static final int VERSION = 1;

    /** The magic that opens every unit, so a file that is not one is rejected at the first line. */
    static final String MAGIC = "cpz-sim-datacenter-archive";

    /** What separates the elements of a list inside one field. */
    static final char LIST_SEPARATOR = ';';

    private SiteArchiveSchema() {
        throw new AssertionError("SiteArchiveSchema is a description and is not instantiable");
    }

    /** What a column holds. */
    enum Type {
        /** A whole number that fits an {@code int}. */
        INT,
        /** A whole number that fits a {@code long}. */
        LONG,
        /** A {@code double}, written so that it reads back bit for bit. */
        DOUBLE,
        /** {@code true} or {@code false}. */
        BOOLEAN,
        /** Text. */
        STRING,
        /** Text elements joined with {@value #LIST_SEPARATOR}. */
        LIST
    }

    /**
     * One column of one section.
     *
     * @param name     how it is written in the header line
     * @param type     what it holds
     * @param nullable whether an empty field means absence here
     * @param unit     the unit of the value, for a person reading the schema
     */
    record Column(String name, Type type, boolean nullable, String unit) {

        Column {
            Objects.requireNonNull(name, "name cannot be null");
            Objects.requireNonNull(type, "type cannot be null");
            Objects.requireNonNull(unit, "unit cannot be null");
            if (name.isBlank()) throw new IllegalArgumentException("a column needs a name");
            if (nullable && type == Type.STRING && unit.contains("may be empty"))
                throw new IllegalArgumentException("a nullable STRING column that may hold the empty"
                        + " string would make an empty field ambiguous: " + name);
        }

        private static Column of(String name, Type type, String unit) {
            return new Column(name, type, false, unit);
        }

        private static Column nullable(String name, Type type, String unit) {
            return new Column(name, type, true, unit);
        }
    }

    /** The sections of a unit, in the order they are written. */
    enum Section {

        /** The run: one row, the same in every unit of the run. */
        RUN(List.of(
                Column.of("run_id", Type.STRING, "identifier"),
                Column.of("site_name", Type.STRING, "name"),
                Column.of("room_code", Type.STRING, "identifier"),
                Column.of("room_seed", Type.LONG, "seed"),
                Column.of("step_nanos", Type.LONG, "ns"),
                Column.of("period_nanos", Type.LONG, "ns"),
                Column.of("declared_rooms", Type.LIST, "room codes, declared order"),
                Column.of("declared_aisles", Type.LIST, "aisle codes of this room, declared order"))),

        /** The unit: one row, what this file covers and how much of it. */
        META(List.of(
                Column.of("schema_version", Type.INT, "version"),
                Column.of("period_index", Type.LONG, "period"),
                Column.of("period_start_nanos", Type.LONG, "ns, exclusive"),
                Column.of("period_end_nanos", Type.LONG, "ns, inclusive"),
                Column.of("first_tick_index", Type.LONG, "tick"),
                Column.of("last_tick_index", Type.LONG, "tick"),
                Column.of("tick_count", Type.INT, "ticks"),
                Column.of("complete", Type.BOOLEAN, "whether the period ran to its end"),
                Column.of("room_tick_rows", Type.INT, "rows"),
                Column.of("rack_tick_rows", Type.INT, "rows"),
                Column.of("server_tick_rows", Type.INT, "rows"),
                Column.of("cooling_unit_tick_rows", Type.INT, "rows"),
                Column.of("cooling_zone_tick_rows", Type.INT, "rows"))),

        /** The room, once per tick. */
        ROOM_TICK(List.of(
                Column.of("tick_index", Type.LONG, "tick"),
                Column.of("elapsed_seconds", Type.DOUBLE, "s"),
                Column.of("elapsed_nanos", Type.LONG, "ns, the exact simulated time"),
                Column.of("ambient_temperature_celsius", Type.DOUBLE, "C"),
                Column.of("average_online_server_temperature_celsius", Type.DOUBLE,
                        "C, NaN with none online"),
                Column.of("total_it_utilization", Type.DOUBLE, "0-1, NaN with none online"),
                Column.of("installed_server_count", Type.INT, "servers"),
                Column.of("online_server_count", Type.INT, "servers"),
                Column.of("idle_it_power_watts", Type.DOUBLE, "W"),
                Column.of("max_it_power_watts", Type.DOUBLE, "W"),
                Column.of("current_it_power_watts", Type.DOUBLE, "W"),
                Column.of("cooling_power_watts", Type.DOUBLE, "W, NaN with no cooling capture"),
                Column.of("total_facility_power_watts", Type.DOUBLE, "W"),
                Column.of("pue", Type.DOUBLE, "ratio"),
                Column.of("consumed_energy_wh", Type.DOUBLE, "Wh, the tick-stage IT integrator"),
                Column.of("facility_present", Type.BOOLEAN, "flag"),
                Column.of("consumed_it_energy_wh", Type.DOUBLE, "Wh, the coupled ledger"),
                Column.of("consumed_room_cooling_energy_wh", Type.DOUBLE, "Wh"),
                Column.of("consumed_rack_cooling_energy_wh", Type.DOUBLE, "Wh"),
                Column.of("facility_it_power_watts", Type.DOUBLE, "W"),
                Column.of("room_cooling_power_watts", Type.DOUBLE, "W"),
                Column.of("rack_cooling_power_watts", Type.DOUBLE, "W"),
                Column.of("energy_pue", Type.DOUBLE, "ratio"),
                Column.of("room_air_present", Type.BOOLEAN, "flag"),
                Column.of("room_air_temperature_celsius", Type.DOUBLE, "C"),
                Column.of("capacity_present", Type.BOOLEAN, "flag"),
                Column.of("used_cooling_capacity_watts", Type.DOUBLE, "W"),
                Column.of("available_cooling_capacity_watts", Type.DOUBLE, "W"),
                Column.of("cooling_capacity_utilization", Type.DOUBLE, "0-1"),
                Column.of("hottest_rack_present", Type.BOOLEAN, "flag"),
                Column.nullable("hottest_rack_column", Type.STRING, "identifier"),
                Column.nullable("hottest_rack_code", Type.STRING, "identifier"),
                Column.of("hottest_rack_average_temperature_celsius", Type.DOUBLE, "C"),
                Column.of("coupled_present", Type.BOOLEAN, "flag"),
                Column.of("input_electrical_energy_joules", Type.DOUBLE, "J"),
                Column.of("server_energy_change_joules", Type.DOUBLE, "J"),
                Column.of("room_air_energy_change_joules", Type.DOUBLE, "J"),
                Column.of("heat_transferred_to_air_joules", Type.DOUBLE, "J"),
                Column.of("removed_heat_joules", Type.DOUBLE, "J"),
                Column.of("environment_heat_loss_joules", Type.DOUBLE, "J"),
                Column.of("rack_air_energy_change_joules", Type.DOUBLE, "J"),
                Column.of("rack_cooling_electrical_energy_joules", Type.DOUBLE, "J"),
                Column.of("rack_removed_heat_joules", Type.DOUBLE, "J"),
                Column.of("rack_heat_rejected_to_room_joules", Type.DOUBLE, "J"),
                Column.of("rack_heat_rejected_external_joules", Type.DOUBLE, "J"),
                Column.of("rack_heat_transferred_to_room_joules", Type.DOUBLE, "J"),
                Column.of("energy_balance_residual_joules", Type.DOUBLE, "J"))),

        /** Each rack, once per tick. */
        RACK_TICK(List.of(
                Column.of("tick_index", Type.LONG, "tick"),
                Column.of("column", Type.STRING, "identifier"),
                Column.of("rack_code", Type.STRING, "identifier"),
                Column.of("installed_server_count", Type.INT, "servers"),
                Column.of("online_server_count", Type.INT, "servers"),
                Column.of("idle_power_watts", Type.DOUBLE, "W"),
                Column.of("max_power_watts", Type.DOUBLE, "W"),
                Column.of("current_power_watts", Type.DOUBLE, "W"),
                Column.of("average_online_temperature_celsius", Type.DOUBLE,
                        "C, NaN with none online"),
                Column.of("representative_temperature_celsius", Type.DOUBLE, "C"),
                Column.of("average_online_utilization", Type.DOUBLE, "0-1, NaN with none online"))),

        /** Each server, once per tick. */
        SERVER_TICK(List.of(
                Column.of("tick_index", Type.LONG, "tick"),
                Column.of("elapsed_seconds", Type.DOUBLE, "s"),
                Column.of("column", Type.STRING, "identifier"),
                Column.of("rack_code", Type.STRING, "identifier"),
                Column.of("slot", Type.STRING, "identifier"),
                Column.of("server_code", Type.STRING, "identifier"),
                Column.of("status", Type.STRING, "HardwareStatus"),
                Column.of("utilization", Type.DOUBLE, "0-1"),
                Column.of("idle_power_watts", Type.DOUBLE, "W"),
                Column.of("max_power_watts", Type.DOUBLE, "W"),
                Column.of("current_power_watts", Type.DOUBLE, "W"),
                Column.of("temperature_current_power_watts", Type.DOUBLE,
                        "W, the power the thermal model used"),
                Column.of("temperature_celsius", Type.DOUBLE, "C"),
                Column.of("thermal_alert_level", Type.STRING, "ThermalAlertLevel"),
                Column.of("thermal_protection_state", Type.STRING, "ThermalProtectionState"),
                Column.of("alert_reasons", Type.LIST, "sorted alert reasons, empty list = none"))),

        /** Each cooling unit, room and rack alike, once per tick. */
        COOLING_UNIT_TICK(List.of(
                Column.of("tick_index", Type.LONG, "tick"),
                Column.of("kind", Type.STRING, "ROOM or RACK"),
                Column.of("unit_code", Type.STRING, "identifier"),
                Column.of("type", Type.STRING, "CoolingUnitType"),
                Column.of("enabled", Type.BOOLEAN, "flag"),
                Column.of("current_airflow_cubic_meters_per_second", Type.DOUBLE, "m3/s"),
                Column.of("current_electrical_power_watts", Type.DOUBLE, "W"),
                Column.of("current_cooling_power_watts", Type.DOUBLE, "W"),
                Column.of("rated_electrical_power_watts", Type.DOUBLE, "W"),
                Column.of("rack_present", Type.BOOLEAN, "flag, RACK only"),
                Column.nullable("column", Type.STRING, "identifier, RACK only"),
                Column.nullable("rack_code", Type.STRING, "identifier, RACK only"),
                Column.nullable("heat_rejection_destination", Type.STRING, "ROOM or EXTERNAL"),
                Column.of("air_temperature_celsius", Type.DOUBLE, "C, RACK only"),
                Column.of("actual_cooling_power_watts", Type.DOUBLE, "W, RACK only"),
                Column.of("heat_transferred_to_room_watts", Type.DOUBLE, "W, RACK only"),
                Column.of("electrical_energy_joules", Type.DOUBLE, "J, RACK only"),
                Column.of("removed_heat_joules", Type.DOUBLE, "J, RACK only"),
                Column.of("rejected_heat_joules", Type.DOUBLE, "J, RACK only"),
                Column.of("air_energy_change_joules", Type.DOUBLE, "J, RACK only"),
                Column.of("server_heat_transferred_to_air_joules", Type.DOUBLE, "J, RACK only"),
                Column.of("heat_transferred_to_room_joules", Type.DOUBLE, "J, RACK only"))),

        /** Each cooling zone, once per tick. */
        COOLING_ZONE_TICK(List.of(
                Column.of("tick_index", Type.LONG, "tick"),
                Column.of("zone_code", Type.STRING, "identifier"),
                Column.of("generated_heat_watts", Type.DOUBLE, "W"),
                Column.of("available_cooling_capacity_watts", Type.DOUBLE, "W"),
                Column.of("used_cooling_capacity_watts", Type.DOUBLE, "W"),
                Column.of("cooling_deficit_watts", Type.DOUBLE, "W"),
                Column.of("supply_airflow_cubic_meters_per_second", Type.DOUBLE, "m3/s"),
                Column.of("exhaust_airflow_cubic_meters_per_second", Type.DOUBLE, "m3/s"),
                Column.of("inlet_air_temperature_celsius", Type.DOUBLE, "C"),
                Column.of("exhaust_air_temperature_celsius", Type.DOUBLE, "C"),
                Column.of("recirculation_fraction", Type.DOUBLE, "0-1")));

        private final List<Column> columns;

        Section(List<Column> columns) {
            this.columns = List.copyOf(columns);
        }

        /**
         * @return the columns of this section, in the order they are written
         */
        List<Column> columns() {
            return columns;
        }

        /**
         * @return how many columns this section has
         */
        int width() {
            return columns.size();
        }

        /**
         * The position of a column.
         *
         * @param name the column to find
         * @return its zero-based position, empty when this section has no such column
         */
        Optional<Integer> indexOf(String name) {
            for (int index = 0; index < columns.size(); index++)
                if (columns.get(index).name().equals(name)) return Optional.of(index);
            return Optional.empty();
        }

        /**
         * @return the name this section is written under
         */
        String sectionName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        /**
         * The section a name belongs to.
         *
         * @param sectionName the name as it is written in the file
         * @return the section, empty when no section carries that name
         */
        static Optional<Section> byName(String sectionName) {
            for (Section section : values())
                if (section.sectionName().equals(sectionName)) return Optional.of(section);
            return Optional.empty();
        }
    }

    /**
     * How many columns a unit declares in total, which is what the audited schema counted.
     *
     * @return the sum over the sections
     */
    static int columnCount() {
        int total = 0;
        for (Section section : Section.values()) total += section.width();
        return total;
    }
}
