package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.config.definition.DatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;
import com.cpz.sim.datacenter.config.definition.RackDefinition;
import com.cpz.sim.datacenter.config.definition.RoomScopedDatacenterDefinition;
import com.cpz.sim.datacenter.config.definition.ServerDefinition;
import com.cpz.sim.datacenter.model.RoomCode;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The copy of how a run was set up, kept beside what it produced.
 *
 * <p>D14 asks that the original configuration be preserved per run. The {@code run} section of
 * each archived unit repeats the names and the seed of its own room, which is enough to read that
 * unit and not enough to run the site again: it says nothing about the racks, the servers, the
 * cooling or the thermal parameters. This is the rest of it - one document per run, holding the
 * <b>whole</b> site declaration, the step, the period and every room's effective seed.
 *
 * <h2>It does not depend on a file having existed</h2>
 * <p>The declaration is serialised from the definition the run was actually assembled from, so a
 * site built in code is preserved exactly like one loaded from JSON. Nothing here records a path:
 * a scenario does not have to come from a file, and a file that existed may not exist later.
 *
 * <h2>The body is the schema the loader already reads</h2>
 * <p>{@code site} is written in the very shape {@code JsonDatacenterConfigLoader.loadSite} accepts,
 * so recovering a run means handing that member to the loader. No new schema is imposed on anyone:
 * the envelope around it carries only what the envelope is for.
 *
 * <h2>Verifiable, and only what is there</h2>
 * <p>The first line names the format, its version and the SHA-256 of everything after it, so a
 * document that was truncated or edited is refused rather than used. Absent blocks stay absent: a
 * definition with no health section is written without one, never with a null, because inventing a
 * default here would turn "the run did not configure this" into "the run configured this".
 *
 * <h2>The declaration is the declaration</h2>
 * <p>{@code site} is the configuration the run was given, exactly as it was given: a room that
 * declares {@code UTILIZATION_DRIVEN} and is run as {@code POWER_DRIVEN} is written here declaring
 * {@code UTILIZATION_DRIVEN}. What the run actually used is recorded <b>beside</b> it, room by
 * room, in {@code effectiveModes}, which covers every room of the site and not only the replayed
 * ones. The two are kept apart on purpose: with only the final modes there is no way back to the
 * declaration, and with only the declaration there is no way to know what ran.
 *
 * <p>This is what changed in version {@code 3}. A version {@code 2} document, which this reader
 * still accepts, recorded the <em>effective</em> declaration under {@code site} and no separate
 * modes; reading one back therefore yields no {@link #effectiveModes()} at all rather than a
 * guess, and its {@code site} block has to be read for what it is.
 *
 * <h2>What a replaying run adds</h2>
 * <p>A run driven by recorded observations also says which ones, so that what it produced can be
 * read back years later and tied to the data behind it: the grid it asked for, and per room the
 * declared identity of its dataset, the exchange it belongs to, the effective mode, the retention
 * and the SHA-256 of the bytes that were actually imported. It does <b>not</b> carry the
 * observations themselves and it does not carry the path a workbook was read from: a path is a
 * private detail of the machine that ran it, and a digest identifies the file without disclosing
 * where it lived. A run that replays nothing writes no such block at all.
 *
 * @param runId        the run this describes
 * @param siteName     the name the site declaration carries
 * @param timeStep     the step every room advanced with
 * @param periodLength how much simulated time one archived unit covers
 * @param globalSeed   the seed the room seeds were derived from
 * @param roomSeeds    the effective seed of each room, in declared order
 * @param siteJson     the site declaration as it was given, in the shape the loader reads
 * @param replay       what this run replayed, or {@code null} when it generated everything
 * @param roomModes    the declared and effective mode of every room, copied defensively and in
 *                     declaration order, or {@code null} for a document of a version that did not
 *                     record them; read through {@link #effectiveModes()}
 */
record SiteRunConfiguration(
        String runId,
        String siteName,
        Duration timeStep,
        Duration periodLength,
        long globalSeed,
        Map<RoomCode, Long> roomSeeds,
        String siteJson,
        RunReplay replay,
        List<RunRoomMode> roomModes
) {

    /**
     * What one room declared and what it actually ran with.
     *
     * <p>Recorded for every room, replayed or generated, and equal on both sides whenever the run
     * substituted nothing. Reading the declaration is never a matter of inverting this: the whole
     * declaration is in {@code site}, and this says what was done to it.
     *
     * @param roomCode the room, exactly as declared
     * @param declaredMode the mode its configuration carries
     * @param effectiveMode the mode the run advanced it with
     */
    record RunRoomMode(String roomCode, String declaredMode, String effectiveMode) {

        RunRoomMode {
            Objects.requireNonNull(roomCode, "roomCode cannot be null");
            Objects.requireNonNull(declaredMode, "declaredMode cannot be null");
            Objects.requireNonNull(effectiveMode, "effectiveMode cannot be null");
        }

        /** @return whether the run advanced this room with the mode it declares */
        boolean unchanged() {
            return declaredMode.equals(effectiveMode);
        }
    }

    /**
     * The grid a replaying run asked for, and the datasets each of its rooms was given.
     *
     * @param startUtc the instant its first point named
     * @param points how many points it had
     * @param step the simulated duration between two points, which is also the tick
     * @param rooms one entry per replayed room, in the order the run named them
     */
    record RunReplay(Instant startUtc, int points, Duration step, List<RunDataset> rooms) {

        RunReplay {
            Objects.requireNonNull(startUtc, "startUtc cannot be null");
            Objects.requireNonNull(step, "step cannot be null");
            rooms = List.copyOf(Objects.requireNonNull(rooms, "rooms cannot be null"));
        }
    }

    /**
     * One room's dataset, by identity and digest rather than by content or location.
     *
     * @param roomCode the room that replayed it
     * @param mode the effective input mode of that room
     * @param datasetId the identity the run declared and the workbook carried
     * @param configurationId the exchange the workbook belongs to
     * @param configurationVersion the version of that exchange
     * @param partId the part the run declared, when it declared one
     * @param sha256 the digest of the bytes that were imported
     * @param maximumHold how long one of its observations stayed usable, exclusive
     */
    record RunDataset(String roomCode, String mode, String datasetId, String configurationId,
            String configurationVersion, String partId, String sha256, Duration maximumHold) {

        RunDataset {
            Objects.requireNonNull(roomCode, "roomCode cannot be null");
            Objects.requireNonNull(mode, "mode cannot be null");
            Objects.requireNonNull(datasetId, "datasetId cannot be null");
            Objects.requireNonNull(configurationId, "configurationId cannot be null");
            Objects.requireNonNull(configurationVersion, "configurationVersion cannot be null");
            Objects.requireNonNull(sha256, "sha256 cannot be null");
            Objects.requireNonNull(maximumHold, "maximumHold cannot be null");
        }

        /** @return the part the run declared, when it declared one */
        Optional<String> declaredPart() {
            return Optional.ofNullable(partId);
        }
    }

    /**
     * The version this writer produces.
     *
     * <p>Version {@code 1} had no {@code replay} block; version {@code 2} added it and wrote the
     * effective declaration under {@code site}; version {@code 3} writes the declaration as it was
     * given and records the effective modes separately. All three are still read, because a run
     * archived under an older writer is not an unreadable run.
     */
    static final int VERSION = 3;

    /** The oldest envelope this reader understands. */
    static final int OLDEST_READABLE_VERSION = 1;

    /** The magic that opens the document. */
    static final String MAGIC = "cpz-sim-datacenter-run-configuration";

    /** The name the document is published under inside the run's directory. */
    static final String FILE_NAME = "run-configuration.json";

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .serializationInclusion(JsonInclude.Include.NON_NULL)
            .build();

    SiteRunConfiguration {
        Objects.requireNonNull(runId, "runId cannot be null");
        Objects.requireNonNull(siteName, "siteName cannot be null");
        Objects.requireNonNull(timeStep, "timeStep cannot be null");
        Objects.requireNonNull(periodLength, "periodLength cannot be null");
        Objects.requireNonNull(siteJson, "siteJson cannot be null");
        roomSeeds = Map.copyOf(Objects.requireNonNull(roomSeeds, "roomSeeds cannot be null"));
        // Absence is a value here, so a null list stays null rather than becoming an empty one;
        // a list that is there is copied, because a caller that keeps its own must not be able to
        // change what this document says afterwards.
        if (roomModes != null)
            roomModes = List.copyOf(roomModes);
        if (siteJson.isBlank()) throw new IllegalArgumentException("siteJson cannot be blank");
    }

    /**
     * Reads how a run that generated everything was set up.
     *
     * @param site       the declaration the run was assembled from
     * @param identity   the names of the run
     * @param seedPolicy the seeds its rooms were built from
     * @param policy     where it writes and how long a period lasts
     * @return the configuration of that run
     */
    static SiteRunConfiguration of(DatacenterSiteDefinition site, SiteSeriesIdentity identity,
            RoomSeedPolicy seedPolicy, SiteArchivePolicy policy) {
        return of(site, site, identity, seedPolicy, policy, null);
    }

    /**
     * The declared and effective mode of every room, when the document records them.
     *
     * @return one entry per room in declaration order, or empty for a document of a version that
     *         did not record them
     */
    Optional<List<RunRoomMode>> effectiveModes() {
        return Optional.ofNullable(roomModes);
    }

    /**
     * What this run replayed, when it replayed anything.
     *
     * @return the grid and the datasets, or empty for a run that generated everything
     */
    Optional<RunReplay> replayed() {
        return Optional.ofNullable(replay);
    }

    /**
     * Reads how a run was set up.
     *
     * @param site       the declaration the run was assembled from
     * @param identity   the names of the run
     * @param seedPolicy the seeds its rooms were built from
     * @param policy     where it writes and how long a period lasts
     * @return the configuration of that run
     */
    static SiteRunConfiguration of(DatacenterSiteDefinition declared,
            DatacenterSiteDefinition effective, SiteSeriesIdentity identity,
            RoomSeedPolicy seedPolicy, SiteArchivePolicy policy, SiteDatasetImport datasets) {
        Objects.requireNonNull(declared, "declared cannot be null");
        Objects.requireNonNull(effective, "effective cannot be null");
        Objects.requireNonNull(identity, "identity cannot be null");
        Objects.requireNonNull(seedPolicy, "seedPolicy cannot be null");
        Objects.requireNonNull(policy, "policy cannot be null");
        Map<RoomCode, Long> seeds = new LinkedHashMap<>();
        for (RoomCode room : identity.roomCodes()) seeds.put(room, seedPolicy.seedFor(room));
        return new SiteRunConfiguration(identity.runId(), declared.name(), identity.timeStep(),
                policy.periodLength(), seedPolicy.globalSeed(), seeds, siteDocument(declared),
                replayOf(datasets), modesOf(declared, effective));
    }

    /**
     * The declared and effective mode of every room, in declaration order.
     *
     * <p>Both sites name the same rooms: the effective one is a copy of the declared one with
     * modes substituted, so they are paired by room code and by nothing else.
     */
    private static List<RunRoomMode> modesOf(DatacenterSiteDefinition declared,
            DatacenterSiteDefinition effective) {
        Map<RoomCode, String> running = new LinkedHashMap<>();
        for (RoomScopedDatacenterDefinition room : effective.rooms())
            running.put(room.roomCode(), room.definition().dataInputMode().name());
        List<RunRoomMode> modes = new ArrayList<>();
        for (RoomScopedDatacenterDefinition room : declared.rooms()) {
            String declaredMode = room.definition().dataInputMode().name();
            modes.add(new RunRoomMode(room.roomCode().value(), declaredMode,
                    running.getOrDefault(room.roomCode(), declaredMode)));
        }
        return modes;
    }

    /** The replay block of a run, or nothing at all when it replayed nothing. */
    private static RunReplay replayOf(SiteDatasetImport datasets) {
        if (datasets == null || datasets.roomsByCode().isEmpty()) return null;
        List<RunDataset> rooms = new ArrayList<>();
        datasets.roomsByCode().forEach((room, imported) -> rooms.add(new RunDataset(
                room.value(), imported.mode().name(),
                // The validated identity, not the expected one. Validation already refused any
                // field the run declared and the workbook contradicted, so where a value was
                // declared these are the same string; where it was not, this is the only place the
                // real one survives.
                imported.datasetIdInWorkbook().orElseGet(() -> imported.binding().datasetId()),
                imported.metadataText("configurationId")
                        .orElseGet(() -> imported.binding().configurationId()),
                imported.metadataText("configurationVersion")
                        .orElseGet(() -> imported.binding().configurationVersion()),
                imported.metadataText("partId").orElseGet(() -> imported.binding().partId()
                        .orElse(null)),
                imported.sha256(), imported.maximumHold())));
        SiteDatasetPlan plan = datasets.plan();
        return new RunReplay(plan.startUtc(), plan.points(), plan.step(), rooms);
    }

    /**
     * The whole document, first line included.
     *
     * @return the text to publish
     */
    String document() {
        ObjectNode envelope = MAPPER.createObjectNode();
        envelope.put("runId", runId);
        envelope.put("siteName", siteName);
        envelope.put("timeStepNanos", timeStep.toNanos());
        envelope.put("periodNanos", periodLength.toNanos());
        envelope.put("globalSeed", globalSeed);
        ArrayNode seeds = envelope.putArray("roomSeeds");
        roomSeeds.forEach((room, seed) -> {
            ObjectNode entry = seeds.addObject();
            entry.put("roomCode", room.value());
            entry.put("seed", seed);
        });
        if (replay != null) {
            ObjectNode block = envelope.putObject("replay");
            block.put("startUtc", replay.startUtc().toString());
            block.put("points", replay.points());
            block.put("stepNanos", replay.step().toNanos());
            ArrayNode rooms = block.putArray("rooms");
            for (RunDataset dataset : replay.rooms()) {
                ObjectNode entry = rooms.addObject();
                entry.put("roomCode", dataset.roomCode());
                entry.put("mode", dataset.mode());
                entry.put("datasetId", dataset.datasetId());
                entry.put("configurationId", dataset.configurationId());
                entry.put("configurationVersion", dataset.configurationVersion());
                if (dataset.partId() != null) entry.put("partId", dataset.partId());
                entry.put("sha256", dataset.sha256());
                entry.put("maximumHoldNanos", dataset.maximumHold().toNanos());
            }
        }
        if (roomModes != null) {
            ArrayNode modes = envelope.putArray("effectiveModes");
            for (RunRoomMode mode : roomModes) {
                ObjectNode entry = modes.addObject();
                entry.put("roomCode", mode.roomCode());
                entry.put("declaredMode", mode.declaredMode());
                entry.put("effectiveMode", mode.effectiveMode());
            }
        }
        envelope.set("site", read(siteJson));
        String body = write(envelope);
        return "#" + MAGIC + " " + VERSION + " " + digestOf(body) + "\n" + body + "\n";
    }

    /**
     * Reads a document back and checks it says what it was written as.
     *
     * @param document the whole text, first line included
     * @return what it describes
     * @throws SiteArchiveException if it is not one of these documents, is of an unknown version,
     *                              or its body no longer matches its digest
     */
    static SiteRunConfiguration parse(String document) {
        Objects.requireNonNull(document, "document cannot be null");
        int firstBreak = document.indexOf('\n');
        if (firstBreak < 0)
            throw new SiteArchiveException("a run configuration needs a header line and a body");
        String header = document.substring(0, firstBreak);
        String body = document.substring(firstBreak + 1);
        if (body.endsWith("\n")) body = body.substring(0, body.length() - 1);
        String[] parts = header.split(" ");
        if (parts.length != 3 || !parts[0].equals("#" + MAGIC))
            throw new SiteArchiveException("this is not a run configuration of this archive: "
                    + header);
        int version;
        try {
            version = Integer.parseInt(parts[1]);
        } catch (NumberFormatException malformed) {
            throw new SiteArchiveException("a run configuration must say which version it is: "
                    + header, malformed);
        }
        if (version < OLDEST_READABLE_VERSION || version > VERSION)
            throw new SiteArchiveException("this run configuration is version " + version
                    + " and this reader knows versions " + OLDEST_READABLE_VERSION + " to "
                    + VERSION + "; it will not guess");
        String found = digestOf(body);
        if (!found.equals(parts[2]))
            throw new SiteArchiveException("this run configuration no longer matches its own"
                    + " digest: the header says " + parts[2] + " and the body is " + found);

        JsonNode envelope = read(body);
        Map<RoomCode, Long> seeds = new LinkedHashMap<>();
        for (JsonNode entry : envelope.path("roomSeeds"))
            seeds.put(new RoomCode(entry.path("roomCode").asText()), entry.path("seed").asLong());
        // A version 1 document simply has no replay block, and an absent block stays absent
        // rather than becoming an empty run that replayed nothing in particular.
        JsonNode block = envelope.path("replay");
        RunReplay replayed = block.isMissingNode() || block.isNull() ? null : new RunReplay(
                Instant.parse(block.path("startUtc").asText()),
                block.path("points").asInt(),
                Duration.ofNanos(block.path("stepNanos").asLong()),
                datasetsOf(block.path("rooms")));
        // Same rule for the modes: a version that did not record them leaves them absent, and
        // absent is what comes back. Nothing is derived from the declaration to fill the gap.
        JsonNode modes = envelope.path("effectiveModes");
        List<RunRoomMode> roomModes = modes.isMissingNode() || modes.isNull() ? null
                : modesOf(modes);
        return new SiteRunConfiguration(
                envelope.path("runId").asText(),
                envelope.path("siteName").asText(),
                Duration.ofNanos(envelope.path("timeStepNanos").asLong()),
                Duration.ofNanos(envelope.path("periodNanos").asLong()),
                envelope.path("globalSeed").asLong(),
                seeds,
                write(envelope.path("site")),
                replayed,
                roomModes);
    }

    private static List<RunRoomMode> modesOf(JsonNode modes) {
        List<RunRoomMode> rooms = new ArrayList<>();
        for (JsonNode entry : modes)
            rooms.add(new RunRoomMode(entry.path("roomCode").asText(),
                    entry.path("declaredMode").asText(), entry.path("effectiveMode").asText()));
        return rooms;
    }

    private static List<RunDataset> datasetsOf(JsonNode rooms) {
        List<RunDataset> datasets = new ArrayList<>();
        for (JsonNode entry : rooms)
            datasets.add(new RunDataset(
                    entry.path("roomCode").asText(),
                    entry.path("mode").asText(),
                    entry.path("datasetId").asText(),
                    entry.path("configurationId").asText(),
                    entry.path("configurationVersion").asText(),
                    entry.hasNonNull("partId") ? entry.path("partId").asText() : null,
                    entry.path("sha256").asText(),
                    Duration.ofNanos(entry.path("maximumHoldNanos").asLong())));
        return datasets;
    }

    /**
     * The seed one room was built from.
     *
     * @param room the room to read
     * @return its effective seed
     * @throws IllegalArgumentException if the run had no such room
     */
    long seedOf(RoomCode room) {
        Long seed = roomSeeds.get(Objects.requireNonNull(room, "room cannot be null"));
        if (seed == null)
            throw new IllegalArgumentException("this run has no room '" + room.value() + "'");
        return seed;
    }

    // The site declaration

    /**
     * Writes the site in the shape the loader reads.
     *
     * <p>Most of a definition is records, which serialise by themselves. {@code racks} and
     * {@code servers} are not: they are hand-written classes whose accessors are not bean getters,
     * so Jackson sees nothing in them and would write two arrays of empty objects. They are
     * written here field by field, under exactly the names their deserialisers accept, and an
     * optional field is written only when the definition actually has it.
     */
    private static String siteDocument(DatacenterSiteDefinition site) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("name", site.name());
        ArrayNode rooms = root.putArray("rooms");
        for (RoomScopedDatacenterDefinition room : site.rooms()) rooms.add(roomNode(room.definition()));
        return write(root);
    }

    private static ObjectNode roomNode(DatacenterDefinition definition) {
        ObjectNode room = MAPPER.valueToTree(definition);
        ObjectNode layout = (ObjectNode) room.get("layout");
        if (layout != null && definition.layout().racks() != null) {
            ArrayNode racks = MAPPER.createArrayNode();
            for (RackDefinition rack : definition.layout().racks()) racks.add(rackNode(rack));
            layout.set("racks", racks);
        }
        if (definition.servers() != null) {
            ArrayNode servers = MAPPER.createArrayNode();
            for (ServerDefinition server : definition.servers()) servers.add(serverNode(server));
            room.set("servers", servers);
        }
        return room;
    }

    private static ObjectNode rackNode(RackDefinition rack) {
        ObjectNode node = MAPPER.createObjectNode();
        putIfPresent(node, "code", rack.code());
        putIfPresent(node, "column", rack.column());
        putIfPresent(node, "row", rack.row());
        if (rack.hasSlotCount() && rack.slotCount() != null) node.put("slotCount", rack.slotCount());
        if (rack.hasSlots() && rack.slots() != null) {
            ArrayNode slots = node.putArray("slots");
            rack.slots().forEach(slots::add);
        }
        return node;
    }

    private static ObjectNode serverNode(ServerDefinition server) {
        ObjectNode node = MAPPER.createObjectNode();
        putIfPresent(node, "column", server.column());
        putIfPresent(node, "rackCode", server.rackCode());
        putIfPresent(node, "slot", server.slot());
        putIfPresent(node, "modelCode", server.modelCode());
        putIfPresent(node, "status", server.status());
        if (server.role() != null) node.put("role", server.role().name());
        node.put("workloadFactor", server.workloadFactor());
        return node;
    }

    private static void putIfPresent(ObjectNode node, String name, String value) {
        if (value != null) node.put(name, value);
    }

    // Text

    private static String write(JsonNode node) {
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node);
        } catch (JsonProcessingException impossible) {
            throw new SiteArchiveException("a run configuration could not be written", impossible);
        }
    }

    private static JsonNode read(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (JsonProcessingException malformed) {
            throw new SiteArchiveException("a run configuration holds text that is not JSON",
                    malformed);
        }
    }

    private static String digestOf(String body) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 is required to verify a run configuration",
                    missing);
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte octet : digest.digest(body.getBytes(StandardCharsets.UTF_8)))
            hex.append(String.format("%02x", octet));
        return hex.toString();
    }
}
