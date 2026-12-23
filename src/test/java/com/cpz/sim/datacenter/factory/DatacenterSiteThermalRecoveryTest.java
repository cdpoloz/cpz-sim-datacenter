package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.model.HardwareStatus;
import com.cpz.sim.datacenter.model.RoomCode;
import com.cpz.sim.datacenter.model.ServerLocation;
import com.cpz.sim.datacenter.model.ThermalProtectionState;
import com.cpz.sim.datacenter.model.ThermalRestartPolicy;
import com.cpz.sim.datacenter.snapshot.ServerHealthSnapshot;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Asking a thermally shut-down server to come back, and everything that must not be a way round it.
 *
 * <p>Shutdown is induced deterministically rather than waited for: the rooms below start their
 * servers above the shutdown threshold, so the protection controller trips on tick 1, before any
 * input has run. From there each variant isolates <b>one</b> of the conditions the model imposes —
 * the restart temperature, the minimum shutdown time, the restart policy — by making the other two
 * trivially satisfied, which is the only way to show that none of them is being skipped.
 *
 * <p>With a 30 s step the controller evaluates tick {@code n} at elapsed time {@code 30(n-1)}, and
 * the shutdown of tick 1 is recorded at elapsed time {@code 0}; that is where the tick numbers in
 * the minimum-time cases come from.
 *
 * @author CPZ
 */
class DatacenterSiteThermalRecoveryTest {

    private static final Duration STEP = Duration.ofSeconds(30);
    private static final long SEED = 1234L;
    private static final RoomCode ROOM = new RoomCode("ROOM-T");
    private static final ServerLocation SERVER = new ServerLocation("C01", "R01", "S01");

    /** Reachable by cooling; the servers fall below it from tick 2. */
    private static final double REACHABLE_RESTART = 27.0;
    /**
     * Below anything the servers reach while shut down, so temperature never grants a restart.
     *
     * <p>A server held out of service draws only its shutdown power, and with the thermal constants
     * of this room it settles just under 19 °C. Fifteen is therefore out of reach for good, while
     * still satisfying the model's own ordering of the four thresholds.
     */
    private static final double UNREACHABLE_RESTART = 15.0;

    // Fixtures

    private static DatacenterSiteCoordinator site(double restart, double minimumSeconds,
            ThermalRestartPolicy policy) {
        // The model requires restart <= throttleRecovery < throttle < shutdown, so the recovery
        // threshold follows the restart one whenever that is the lower of the two.
        return new DatacenterSiteCoordinator(SiteServerFixtures.siteOf("Thermal",
                SiteServerFixtures.thermalRoom("ROOM-T", SiteServerFixtures.protection(
                        29.0, 28.0, Math.min(restart, 27.0), restart, minimumSeconds, policy))),
                STEP, RoomSeedPolicy.of(SEED));
    }

    private static ServerHealthSnapshot health(DatacenterSiteCoordinator site) {
        return SiteServerFixtures.health(site, ROOM, SERVER);
    }

    private static void assertShutDown(DatacenterSiteCoordinator site, String where) {
        ServerHealthSnapshot health = health(site);
        assertEquals(HardwareStatus.OFFLINE, health.status(), where);
        assertEquals(ThermalProtectionState.SHUTDOWN, health.thermalProtectionState(), where);
    }

    private static void assertRecovered(DatacenterSiteCoordinator site, String where) {
        ServerHealthSnapshot health = health(site);
        assertEquals(ThermalProtectionState.NORMAL, health.thermalProtectionState(), where);
        assertTrue(health.status() != HardwareStatus.OFFLINE, where + ": back in service");
    }

    private static SiteOperationRejection onRefusal(DatacenterSiteCoordinator site) {
        return assertThrows(SiteOperationRejectedException.class,
                () -> site.powerOnServer(ROOM, SERVER)).rejection();
    }

    private static SiteOperationRejection requestRefusal(DatacenterSiteCoordinator site) {
        return assertThrows(SiteOperationRejectedException.class,
                () -> site.requestServerThermalRestart(ROOM, SERVER)).rejection();
    }

    // 1. Shutdown is induced on tick 1, deterministically

    @Test
    void shouldShutTheServerDownOnTheFirstTick() {
        DatacenterSiteCoordinator site = site(REACHABLE_RESTART, 0.0, ThermalRestartPolicy.MANUAL);

        site.step();

        assertShutDown(site, "tick 1");
        assertEquals(0.0, health(site).utilization(), "a shut-down server carries no load");
    }

    // 2. The two forbidden transitions

    @Test
    void shouldRefuseToSwitchOnAServerThatIsThermallyShutDown() {
        DatacenterSiteCoordinator site = site(REACHABLE_RESTART, 0.0, ThermalRestartPolicy.MANUAL);
        site.step();
        assertShutDown(site, "tick 1");

        SiteOperationRejection rejection = onRefusal(site);

        assertEquals(SiteOperationReason.THERMAL_SHUTDOWN_BLOCKS_POWER_ON, rejection.reason());
        assertEquals(SiteOperationKind.SERVER_POWER_ON, rejection.operation());
        assertEquals(Optional.of(SERVER), rejection.server());
        site.step();
        assertShutDown(site, "after the refusal the server is still protected");
    }

    @Test
    void shouldRefuseARestartRequestForAServerThatIsNotShutDown() {
        DatacenterSiteCoordinator site = site(REACHABLE_RESTART, 0.0, ThermalRestartPolicy.MANUAL);

        // Before any tick, protection has not run and the server is simply operating.
        assertEquals(SiteOperationReason.NOT_THERMALLY_SHUT_DOWN, requestRefusal(site).reason());

        site.step();
        site.powerOffServer(ROOM, SERVER);
        assertEquals(SiteOperationReason.NOT_THERMALLY_SHUT_DOWN, requestRefusal(site).reason(),
                "a server an operator switched off has nothing to recover from either");
    }

    // 3. Each condition, on its own

    @Test
    void shouldWaitForTheRestartTemperatureWhenNothingElseBlocksIt() {
        // Minimum time zero and an automatic policy, so only the temperature can hold it back.
        DatacenterSiteCoordinator site = site(UNREACHABLE_RESTART, 0.0, ThermalRestartPolicy.AUTOMATIC);

        for (int tick = 1; tick <= 6; tick++) {
            site.step();
            assertShutDown(site, "tick " + tick);
            assertTrue(health(site).temperatureCelsius() > UNREACHABLE_RESTART,
                    "tick " + tick + ": still above the restart temperature");
        }
    }

    @Test
    void shouldRecoverAsSoonAsTheRestartTemperatureIsReached() {
        DatacenterSiteCoordinator reachable = site(REACHABLE_RESTART, 0.0,
                ThermalRestartPolicy.AUTOMATIC);
        DatacenterSiteCoordinator unreachable = site(UNREACHABLE_RESTART, 0.0,
                ThermalRestartPolicy.AUTOMATIC);

        reachable.step();
        assertShutDown(reachable, "tick 1");
        reachable.step();
        unreachable.step();
        unreachable.step();

        assertRecovered(reachable, "tick 2, once the temperature qualifies");
        assertShutDown(unreachable, "while the unreachable threshold keeps its own server down");
    }

    @Test
    void shouldWaitForTheMinimumShutdownTimeWhenTheTemperatureAlreadyQualifies() {
        // 120 s of minimum time: the controller grants it at tick 5, where elapsed time is 120.
        DatacenterSiteCoordinator site = site(REACHABLE_RESTART, 120.0, ThermalRestartPolicy.AUTOMATIC);

        site.step();
        assertShutDown(site, "tick 1");
        for (int tick = 2; tick <= 4; tick++) {
            site.step();
            assertShutDown(site, "tick " + tick + ": the temperature qualifies, the time does not");
            assertTrue(health(site).temperatureCelsius() <= REACHABLE_RESTART,
                    "tick " + tick + ": and it really does qualify");
        }

        site.step();

        assertRecovered(site, "tick 5, once 120 s have passed");
    }

    @Test
    void shouldRecoverByItselfUnderAnAutomaticPolicyAndNotUnderAManualOne() {
        DatacenterSiteCoordinator automatic = site(REACHABLE_RESTART, 0.0, ThermalRestartPolicy.AUTOMATIC);
        DatacenterSiteCoordinator manual = site(REACHABLE_RESTART, 0.0, ThermalRestartPolicy.MANUAL);

        automatic.step();
        manual.step();
        automatic.step();
        manual.step();

        assertRecovered(automatic, "an automatic policy needs no request");
        assertShutDown(manual, "a manual one waits for one");
        for (int tick = 3; tick <= 6; tick++) {
            manual.step();
            assertShutDown(manual, "tick " + tick + ": still no request");
        }
    }

    @Test
    void shouldRecoverUnderAManualPolicyOnceTheRequestIsMade() {
        DatacenterSiteCoordinator site = site(REACHABLE_RESTART, 0.0, ThermalRestartPolicy.MANUAL);
        site.step();
        site.step();
        assertShutDown(site, "tick 2");

        site.requestServerThermalRestart(ROOM, SERVER);
        site.step();

        assertRecovered(site, "tick 3, with the request granted");
    }

    @Test
    void shouldNotLetTheRequestSkipTheMinimumTime() {
        DatacenterSiteCoordinator site = site(REACHABLE_RESTART, 120.0, ThermalRestartPolicy.MANUAL);
        site.step();

        site.requestServerThermalRestart(ROOM, SERVER);

        for (int tick = 2; tick <= 4; tick++) {
            site.step();
            assertShutDown(site, "tick " + tick + ": a request does not shorten the minimum time");
        }
        site.step();
        assertRecovered(site, "tick 5, once the time the model requires has passed");
    }

    @Test
    void shouldNotLetTheRequestSkipTheRestartTemperature() {
        DatacenterSiteCoordinator site = site(UNREACHABLE_RESTART, 0.0, ThermalRestartPolicy.MANUAL);
        site.step();

        for (int i = 0; i < 3; i++) site.requestServerThermalRestart(ROOM, SERVER);

        for (int tick = 2; tick <= 6; tick++) {
            site.step();
            assertShutDown(site, "tick " + tick + ": the temperature condition still holds it down");
        }
    }

    // 4. An explicit power-off takes the server over

    @Test
    void shouldCancelTheAutomaticRecoveryWithAnExplicitPowerOff() {
        DatacenterSiteCoordinator site = site(REACHABLE_RESTART, 120.0, ThermalRestartPolicy.AUTOMATIC);
        site.step();
        assertShutDown(site, "tick 1");

        site.powerOffServer(ROOM, SERVER);

        for (int tick = 2; tick <= 6; tick++) {
            site.step();
            ServerHealthSnapshot health = health(site);
            assertEquals(HardwareStatus.OFFLINE, health.status(), "tick " + tick);
            assertEquals(ThermalProtectionState.NORMAL, health.thermalProtectionState(),
                    "tick " + tick + ": protection no longer owns this server");
        }
        assertEquals(SiteOperationReason.NOT_THERMALLY_SHUT_DOWN, requestRefusal(site).reason(),
                "and there is no shutdown left to recover from");
    }

    @Test
    void shouldCancelARequestAlreadyMadeWithAnExplicitPowerOff() {
        DatacenterSiteCoordinator site = site(REACHABLE_RESTART, 120.0, ThermalRestartPolicy.MANUAL);
        site.step();
        site.requestServerThermalRestart(ROOM, SERVER);

        site.powerOffServer(ROOM, SERVER);

        for (int tick = 2; tick <= 6; tick++) {
            site.step();
            assertEquals(HardwareStatus.OFFLINE, health(site).status(),
                    "tick " + tick + ": the request did not survive the power-off");
            assertEquals(ThermalProtectionState.NORMAL, health(site).thermalProtectionState(),
                    "tick " + tick);
        }
    }

    @Test
    void shouldTellApartTheTwoReasonsAServerIsOffline() {
        DatacenterSiteCoordinator site = site(REACHABLE_RESTART, 120.0, ThermalRestartPolicy.MANUAL);
        site.step();
        assertEquals(HardwareStatus.OFFLINE, health(site).status());

        // Offline because of protection: switching it on is refused.
        assertEquals(SiteOperationReason.THERMAL_SHUTDOWN_BLOCKS_POWER_ON, onRefusal(site).reason());

        site.powerOffServer(ROOM, SERVER);

        // Offline because of an operator, with the very same status: switching it on is allowed.
        assertEquals(HardwareStatus.OFFLINE, health(site).status(), "the published status is the same");
        site.powerOnServer(ROOM, SERVER);
        site.step();
        assertRecovered(site, "an operator can undo what an operator did");
        assertTrue(health(site).utilization() > 0.0, "and the server takes part again");
    }

    // 5. The mode that installs no protection controller

    @Test
    void shouldHonourTheSameThreeIntentionsInTheObservedTemperatureMode() {
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                SiteServerFixtures.siteOf("Observed",
                        SiteServerFixtures.temperatureDrivenRoom("ROOM-OBS")),
                STEP, RoomSeedPolicy.of(SEED));
        RoomCode observed = new RoomCode("ROOM-OBS");

        site.step();

        // TEMPERATURE_DRIVEN registers no ServerThermalProtectionSystem; its own telemetry input
        // stage evaluates protection instead, against the observed temperature and at the end of
        // the interval rather than at its start. It is a different controller, not the absence of
        // one, so a server of this mode can be in thermal shutdown and the three intentions have
        // to behave there exactly as they do everywhere else.
        assertEquals(ThermalProtectionState.SHUTDOWN,
                SiteServerFixtures.health(site, observed, SERVER).thermalProtectionState());

        SiteOperationRejection refused = assertThrows(SiteOperationRejectedException.class,
                () -> site.powerOnServer(observed, SERVER)).rejection();
        assertEquals(SiteOperationReason.THERMAL_SHUTDOWN_BLOCKS_POWER_ON, refused.reason(),
                "no direct power-on here either");

        // The request is accepted, because there really is a shutdown to recover from. When that
        // mode's controller grants it depends on the observed telemetry, which is this room's
        // authoritative input and not something an order may influence; the conditions themselves
        // are pinned down on the power-derived rooms above.
        site.requestServerThermalRestart(observed, SERVER);
        site.step();

        // And an explicit power-off takes the server over here exactly as it does elsewhere.
        site.powerOffServer(observed, SERVER);
        site.step();
        assertEquals(HardwareStatus.OFFLINE,
                SiteServerFixtures.health(site, observed, SERVER).status(),
                "availability itself works in that mode too");
        assertEquals(ThermalProtectionState.NORMAL,
                SiteServerFixtures.health(site, observed, SERVER).thermalProtectionState(),
                "and protection no longer owns the server");
    }

    @Test
    void shouldRefuseARestartRequestWhereNoProtectionIsConfiguredAtAll() {
        // The alerting room declares no thermal protection on its models, so nothing ever shuts a
        // server down and there is never anything to recover from.
        DatacenterSiteCoordinator site = new DatacenterSiteCoordinator(
                SiteServerFixtures.siteOf("Unprotected", SiteServerFixtures.alertingRoom("ROOM-U")),
                STEP, RoomSeedPolicy.of(SEED));
        RoomCode unprotected = new RoomCode("ROOM-U");

        for (int tick = 1; tick <= 4; tick++) site.step();

        assertEquals(ThermalProtectionState.NORMAL,
                SiteServerFixtures.health(site, unprotected, SERVER).thermalProtectionState());
        SiteOperationRejection rejection = assertThrows(SiteOperationRejectedException.class,
                () -> site.requestServerThermalRestart(unprotected, SERVER)).rejection();
        assertEquals(SiteOperationReason.NOT_THERMALLY_SHUT_DOWN, rejection.reason());
    }

    // 6. A restart of the site discards every thermal intervention

    @Test
    void shouldDiscardAPendingRequestOnARestartOfTheSite() {
        DatacenterSiteCoordinator site = site(REACHABLE_RESTART, 120.0, ThermalRestartPolicy.MANUAL);
        site.step();
        site.requestServerThermalRestart(ROOM, SERVER);

        site.restart();
        site.step();

        assertShutDown(site, "the run starts again and trips again at its own tick 1");
        assertEquals(1L, site.lastCompletedTick().index());
        for (int tick = 2; tick <= 6; tick++) {
            site.step();
            assertShutDown(site, "tick " + tick + ": no request survived the rebuild");
        }
    }
}
