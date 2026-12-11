package com.gta.core.gate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.gta.core.config.GtaConfig;
import com.gta.core.config.GtaPaths;
import com.gta.core.error.ErrorCode;
import com.gta.core.error.GtaException;
import com.gta.core.oracle.AssertionScanner;
import com.gta.core.oracle.OracleLock;
import com.gta.core.oracle.OracleShard;
import com.gta.core.run.TestOutcome;
import com.gta.core.spec.SpecParser;
import com.gta.core.spec.SpecTestData;
import com.gta.core.util.ProcessRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Gate decisions against a real base branch in a temporary git repository. */
class GateTest {
    static final String ITEM = "order.create/s01#component-01";
    static final String TEST_CLASS = "com.acme.OrderCreateIT";
    static final String TEST_V1 = """
            package com.acme;
            class OrderCreateIT {
                @Test
                @Tag("scenario:order.create/s01")
                void shouldCreate() {
                    assertThat(status).isEqualTo(201);
                    assertThat(total).isEqualTo("50.00");
                }
            }
            """;

    @TempDir
    Path root;

    GtaPaths paths;

    private void git(String... args) {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.email=t@example.com", "-c", "user.name=t"));
        cmd.addAll(List.of(args));
        ProcessRunner.run(root, Duration.ofSeconds(30), Map.of(), cmd);
    }

    private String fingerprint() {
        AssertionScanner.ScenarioOracle o =
                AssertionScanner.scan(paths.testSource(TEST_CLASS), "order.create/s01", paths.testResources());
        return OracleLock.fingerprint(o.assertionStatements().stream()
                .filter(s -> s.contains("201") || s.contains("50.00"))
                .toList());
    }

    private void writeShard(String relockedBy, String reason, String relockedAt) {
        OracleShard.Entry e = new OracleShard.Entry();
        e.scenarioRevision = SpecParser.parseText(SpecTestData.CREATE_ORDER)
                .scenario("order.create/s01")
                .orElseThrow()
                .revision();
        e.fingerprint = fingerprint();
        e.tokens = List.of("201", "50.00");
        e.testClass = TEST_CLASS;
        e.source = "observed";
        e.relockedBy = relockedBy;
        e.reason = reason;
        e.relockedAt = relockedAt;
        OracleShard.write(paths.oracleShard("order.create"), Map.of(ITEM, e));
    }

    private Gate.Result gate() {
        TestOutcome passed = new TestOutcome();
        passed.className = TEST_CLASS;
        passed.method = "shouldCreate";
        passed.outcome = "passed";
        passed.tags = List.of("gta", "scenario:order.create/s01");
        return new Gate(paths, new GtaConfig()).evaluate("main", List.of(passed), List.of());
    }

    private boolean failedWith(Gate.Result r, ErrorCode code) {
        return r.failures.stream().anyMatch(c -> c.code.equals(code.name()) && !c.waived);
    }

    @BeforeEach
    void base() throws Exception {
        paths = new GtaPaths(root);
        Files.createDirectories(paths.spec("order.create").getParent());
        Files.writeString(
                paths.spec("order.create"),
                SpecTestData.CREATE_ORDER.replace("status=draft", "status=approved rev=R2"));
        Files.createDirectories(paths.testSource(TEST_CLASS).getParent());
        Files.writeString(paths.testSource(TEST_CLASS), TEST_V1);
        writeShard("alice@corp", "first relock", "2026-10-01T10:00:00Z");
        git("init", "-q", "-b", "main");
        git("add", "-A");
        git("commit", "-qm", "base");
        git("checkout", "-q", "-b", "feature");
    }

    @Test
    void shouldPassWhenNothingChanged() {
        Gate.Result r = gate();

        assertFalse(failedWith(r, ErrorCode.GATE_ORACLE_CHANGED_WITHOUT_SPEC), r.failures.toString());
        assertEquals(1, r.checkedScenarios);
    }

    @Test
    void shouldFailWhenALockedAssertionChangesWithoutARelock() throws Exception {
        Files.writeString(
                paths.testSource(TEST_CLASS), TEST_V1.replace("isEqualTo(\"50.00\")", "isNotEqualTo(\"50.00\")"));

        assertTrue(failedWith(gate(), ErrorCode.GATE_ORACLE_CHANGED_WITHOUT_SPEC));
    }

    @Test
    void shouldAcceptASecondRelockByTheSamePerson() throws Exception {
        Files.writeString(
                paths.testSource(TEST_CLASS), TEST_V1.replace("isEqualTo(\"50.00\")", "isNotEqualTo(\"50.00\")"));
        writeShard("alice@corp", "second relock", "2026-11-04T09:00:00Z");

        Gate.Result r = gate();

        assertFalse(failedWith(r, ErrorCode.GATE_ORACLE_CHANGED_WITHOUT_SPEC), r.failures.toString());
        assertTrue(
                r.concerns.stream().anyMatch(c -> c.code.equals(ErrorCode.GATE_RELOCKED.name())),
                r.concerns.toString());
    }

    @Test
    void shouldFailWhenATestOfTheBaseNoLongerPasses() {
        TestOutcome failed = new TestOutcome();
        failed.className = TEST_CLASS;
        failed.outcome = "failed";
        failed.tags = List.of("scenario:order.create/s01");

        Gate.Result r = new Gate(paths, new GtaConfig()).evaluate("main", List.of(failed), List.of());

        assertTrue(failedWith(r, ErrorCode.GATE_SCENARIO_REGRESSED));
        assertEquals("fail", r.decision);
    }

    @Test
    void shouldApplyNoWaiverWhenAnEntryOfTheWaiverFileIsBad() throws Exception {
        String valid = "{\"code\":\"GATE_SCENARIO_REGRESSED\",\"target\":\"order.create/s01\","
                + "\"reason\":\"known\",\"expires\":\"2999-01-01\"}";
        String bad = "{\"code\":\"X\",\"target\":\"y\",\"expires\":\"soon\"}";
        git("checkout", "-q", "main");
        Files.writeString(paths.waivers(), "[" + valid + "," + bad + "]");
        git("add", "-A");
        git("commit", "-qm", "waivers with a bad entry");
        git("checkout", "-q", "-b", "feature-2");
        TestOutcome failed = new TestOutcome();
        failed.className = TEST_CLASS;
        failed.outcome = "failed";
        failed.tags = List.of("scenario:order.create/s01");

        Gate.Result r = new Gate(paths, new GtaConfig()).evaluate("main", List.of(failed), List.of());

        assertEquals("fail", r.decision, "a waiver file that cannot be read to the end waives nothing");
        assertTrue(failedWith(r, ErrorCode.GATE_SCENARIO_REGRESSED));
        assertTrue(
                r.concerns.stream().anyMatch(c -> c.code.equals(ErrorCode.GATE_WAIVERS_UNREADABLE.name())),
                r.concerns.toString());
    }

    @Test
    void shouldFailClosedWhenTheBaseShardIsUnreadable() throws Exception {
        git("checkout", "-q", "main");
        Files.writeString(paths.oracleShard("order.create"), "{ <<<<<<< conflict");
        git("commit", "-qam", "broken shard on base");
        git("checkout", "-q", "-b", "feature-2");
        writeShard("alice@corp", "first relock", "2026-10-01T10:00:00Z");

        assertTrue(failedWith(gate(), ErrorCode.GATE_SHARD_UNREADABLE));
    }

    @Test
    void shouldFailOnceInsteadOfAbortingWhenTheShardOfAChangedSpecIsUnreadable() throws Exception {
        Files.writeString(
                paths.spec("order.create"),
                Files.readString(paths.spec("order.create"))
                        .replace("status=approved rev=R2", "status=approved rev=R3"));
        Files.writeString(paths.oracleShard("order.create"), "{ <<<<<<< conflict");
        git("commit", "-qam", "spec change and a conflicted shard");

        Gate.Result r = gate();

        assertEquals(
                1,
                r.failures.stream()
                        .filter(c -> c.code.equals(ErrorCode.GATE_SHARD_UNREADABLE.name()))
                        .count(),
                r.failures.toString());
    }

    /** The base approves a new expectation of s01 while its shard still holds the lock of the old one. */
    private String approveOnBaseBeforeTheTestFollows() {
        git("checkout", "-q", "main");
        String revised = SpecTestData.CREATE_ORDER
                .replace("status=draft", "status=approved rev=R3")
                .replace("the total is `50.00`", "the total is `55.00`");
        try {
            Files.writeString(paths.spec("order.create"), revised);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        git("commit", "-qam", "approve R3");
        git("checkout", "-q", "-B", "feature");
        return SpecParser.parseText(revised)
                .scenario("order.create/s01")
                .orElseThrow()
                .revision();
    }

    @Test
    void shouldStillCheckALockedScenarioThisPrDidNotChangeWhenItsShardLagsBehindTheSpec() {
        approveOnBaseBeforeTheTestFollows();
        TestOutcome failed = new TestOutcome();
        failed.className = TEST_CLASS;
        failed.outcome = "failed";
        failed.tags = List.of("scenario:order.create/s01");

        Gate.Result r = new Gate(paths, new GtaConfig()).evaluate("main", List.of(failed), List.of());

        assertTrue(failedWith(r, ErrorCode.GATE_SCENARIO_REGRESSED), "this PR changed no spec: " + r.failures);
    }

    @Test
    void shouldAcceptTheLockOfALaggingScenarioTakenAgainForTheApprovedSpec() throws Exception {
        String revision = approveOnBaseBeforeTheTestFollows();
        Files.writeString(paths.testSource(TEST_CLASS), TEST_V1.replace("\"50.00\"", "\"55.00\""));
        OracleShard.Entry e = new OracleShard.Entry();
        e.scenarioRevision = revision;
        e.tokens = List.of("201", "55.00");
        e.fingerprint = OracleLock.fingerprint(OracleLock.lockedStatements(
                AssertionScanner.scan(paths.testSource(TEST_CLASS), "order.create/s01", paths.testResources())
                        .assertionStatements(),
                e.tokens));
        e.testClass = TEST_CLASS;
        e.source = "observed";
        OracleShard.write(paths.oracleShard("order.create"), Map.of(ITEM, e));

        Gate.Result r = gate();

        assertFalse(failedWith(r, ErrorCode.GATE_ORACLE_CHANGED_WITHOUT_SPEC), "the base approved it: " + r.failures);
    }

    @Test
    void shouldStillFailAnAssertionChangeWhenALaggingLockIsNotTakenAgain() throws Exception {
        approveOnBaseBeforeTheTestFollows();
        Files.writeString(paths.testSource(TEST_CLASS), TEST_V1.replace("\"50.00\"", "\"60.00\""));

        assertTrue(failedWith(gate(), ErrorCode.GATE_ORACLE_CHANGED_WITHOUT_SPEC));
    }

    @Test
    void shouldReportADisabledTestOfTheBaseAsUnverified() {
        TestOutcome skipped = new TestOutcome();
        skipped.className = TEST_CLASS;
        skipped.outcome = "skipped";
        skipped.tags = List.of("scenario:order.create/s01");

        Gate.Result r = new Gate(paths, new GtaConfig()).evaluate("main", List.of(skipped), List.of());

        assertTrue(failedWith(r, ErrorCode.GATE_SCENARIO_UNVERIFIED), r.failures.toString());
        assertFalse(failedWith(r, ErrorCode.GATE_SCENARIO_REGRESSED), "a disabled test did not fail");
    }

    @Test
    void shouldReportAFailingTestOfAScenarioAsRegressedEvenWhenAnotherOfItsTestsIsDisabled() {
        TestOutcome skipped = new TestOutcome();
        skipped.className = TEST_CLASS;
        skipped.outcome = "skipped";
        skipped.tags = List.of("scenario:order.create/s01");
        TestOutcome failed = new TestOutcome();
        failed.className = TEST_CLASS;
        failed.outcome = "failed";
        failed.tags = List.of("scenario:order.create/s01");

        Gate.Result r = new Gate(paths, new GtaConfig()).evaluate("main", List.of(skipped, failed), List.of());

        assertTrue(failedWith(r, ErrorCode.GATE_SCENARIO_REGRESSED), r.failures.toString());
    }

    @Test
    void shouldRaiseAConcernWhenASpecWithLockedScenariosIsDeleted() throws Exception {
        Files.delete(paths.spec("order.create"));

        Gate.Result r = gate();

        assertTrue(
                r.concerns.stream().anyMatch(c -> c.code.equals(ErrorCode.GATE_SCENARIOS_UNLOCKED.name())),
                r.concerns.toString());
    }

    @Test
    void shouldStillCheckTheUnchangedLockedScenariosOfASpecThatIsNotApproved() throws Exception {
        Files.writeString(
                paths.spec("order.create"),
                SpecTestData.CREATE_ORDER.replace("status=draft", "status=in-review rev=R3"));

        Gate.Result r = new Gate(paths, new GtaConfig()).evaluate("main", List.of(), List.of());

        assertTrue(failedWith(r, ErrorCode.GATE_SCENARIO_UNVERIFIED), "in review is no exemption: " + r.failures);
        assertTrue(
                r.concerns.stream().anyMatch(c -> c.code.equals(ErrorCode.GATE_SCENARIOS_UNLOCKED.name())),
                r.concerns.toString());
    }

    @Test
    void shouldFailOnWeakMutationStrengthOnlyWhenEnforced() {
        GtaConfig enforced = new GtaConfig();
        enforced.qualityGates.mutation.mode = "enforced";
        enforced.qualityGates.mutation.minStrength = 0.7;

        Gate.Result weak = new Gate(paths, enforced).evaluate("main", List.of(), List.of(), 0.5);
        Gate.Result strong = new Gate(paths, enforced).evaluate("main", List.of(), List.of(), 0.8);
        Gate.Result advisory = new Gate(paths, new GtaConfig()).evaluate("main", List.of(), List.of(), 0.5);

        assertTrue(failedWith(weak, ErrorCode.GATE_MUTATION_BELOW_THRESHOLD), weak.failures.toString());
        assertFalse(failedWith(strong, ErrorCode.GATE_MUTATION_BELOW_THRESHOLD), strong.failures.toString());
        assertFalse(failedWith(advisory, ErrorCode.GATE_MUTATION_BELOW_THRESHOLD), "advisory never fails the gate");
    }

    @Test
    void shouldRefuseABaseThatDoesNotExist() {
        GtaException e = assertThrows(
                GtaException.class,
                () -> new Gate(paths, new GtaConfig()).evaluate("origin/no-such-branch", List.of(), List.of()));

        assertEquals(ErrorCode.ENV_GIT_FAILED, e.code(), "a missing base must not pass the gate");
    }

    @Test
    void shouldRequireATestForARenamedScenarioEvenWhenItsContentIsLocked() throws Exception {
        Files.writeString(
                paths.spec("order.create"),
                SpecTestData.CREATE_ORDER
                        .replace("status=draft", "status=approved rev=R3")
                        .replace("id=order.create/s01 ", "id=order.create/s05 "));

        Gate.Result r = gate();

        assertTrue(
                r.failures.stream()
                        .anyMatch(c -> c.code.equals(ErrorCode.GATE_SCENARIO_UNVERIFIED.name())
                                && c.target.equals("order.create/s05")),
                "another scenario's lock does not verify s05: " + r.failures);
    }

    private void addScenarioS05(OracleShard.Entry lock) throws Exception {
        String spec = Files.readString(paths.spec("order.create"));
        String s05 = """
                #### Scenario: order with a coupon
                <!-- gta: id=order.create/s05 source=observed hint.layer=component -->
                - **WHEN** customer `c-1` posts subtotal `50.00` with coupon `C1`
                - **THEN** the response status is `201`

                """;
        Files.writeString(paths.spec("order.create"), spec.replace("## Invariants", s05 + "## Invariants"));
        Map<String, OracleShard.Entry> shard =
                new java.util.LinkedHashMap<>(OracleShard.read(paths.oracleShard("order.create")));
        lock.scenarioRevision = SpecParser.parse(paths.spec("order.create"))
                .scenario("order.create/s05")
                .orElseThrow()
                .revision();
        shard.put("order.create/s05#component-01", lock);
        OracleShard.write(paths.oracleShard("order.create"), shard);
    }

    @Test
    void shouldFailANewScenarioWhoseLockedTestIsMissingOrFailing() throws Exception {
        OracleShard.Entry lock = new OracleShard.Entry();
        lock.testClass = TEST_CLASS;
        lock.tokens = List.of("201");
        addScenarioS05(lock);

        assertTrue(
                gate().failures.stream()
                        .anyMatch(c -> c.code.equals(ErrorCode.GATE_SCENARIO_UNVERIFIED.name())
                                && c.target.equals("order.create/s05")),
                "a shard entry alone does not verify a scenario whose test is gone");

        TestOutcome s01 = new TestOutcome();
        s01.className = TEST_CLASS;
        s01.method = "shouldCreate";
        s01.outcome = "passed";
        s01.tags = List.of("gta", "scenario:order.create/s01");
        TestOutcome s05 = new TestOutcome();
        s05.className = TEST_CLASS;
        s05.method = "shouldTakeTheCoupon";
        s05.outcome = "failed";
        s05.tags = List.of("gta", "scenario:order.create/s05");
        Gate.Result failing = new Gate(paths, new GtaConfig()).evaluate("main", List.of(s01, s05), List.of());
        assertTrue(failedWith(failing, ErrorCode.GATE_SCENARIO_REGRESSED), failing.failures.toString());

        s05.outcome = "skipped";
        Gate.Result disabled = new Gate(paths, new GtaConfig()).evaluate("main", List.of(s01, s05), List.of());
        assertTrue(failedWith(disabled, ErrorCode.GATE_SCENARIO_UNVERIFIED), disabled.failures.toString());
        assertFalse(failedWith(disabled, ErrorCode.GATE_SCENARIO_REGRESSED), "a disabled test did not fail");

        s05.outcome = "passed";
        Gate.Result passing = new Gate(paths, new GtaConfig()).evaluate("main", List.of(s01, s05), List.of());
        assertFalse(
                passing.failures.stream().anyMatch(c -> "order.create/s05".equals(c.target)),
                passing.failures.toString());
    }

    @Test
    void shouldAcceptARelockThatLocksMoreValuesThanTheBase() throws Exception {
        // the base locked only 201 (a reviewer-checked scenario may lock a subset of its THEN values)
        git("checkout", "-q", "main");
        OracleShard.Entry base =
                OracleShard.read(paths.oracleShard("order.create")).get(ITEM);
        base.tokens = List.of("201");
        AssertionScanner.ScenarioOracle v1 =
                AssertionScanner.scan(paths.testSource(TEST_CLASS), "order.create/s01", paths.testResources());
        base.fingerprint = OracleLock.fingerprint(OracleLock.lockedStatements(v1.assertionStatements(), base.tokens));
        OracleShard.write(paths.oracleShard("order.create"), Map.of(ITEM, base));
        git("commit", "-qam", "base locks 201 only");
        git("checkout", "-q", "-B", "feature");

        // the test changes and a person relocks on both values
        Files.writeString(
                paths.testSource(TEST_CLASS), TEST_V1.replace("isEqualTo(201)", "isEqualTo(201).isNotNull()"));
        AssertionScanner.ScenarioOracle now =
                AssertionScanner.scan(paths.testSource(TEST_CLASS), "order.create/s01", paths.testResources());
        OracleShard.Entry relock =
                OracleShard.read(paths.oracleShard("order.create")).get(ITEM);
        relock.tokens = List.of("201", "50.00");
        relock.fingerprint =
                OracleLock.fingerprint(OracleLock.lockedStatements(now.assertionStatements(), relock.tokens));
        relock.relockedBy = "bob@corp";
        relock.reason = "status assertion rewritten";
        relock.relockedAt = "2026-11-20T09:00:00Z";
        OracleShard.write(paths.oracleShard("order.create"), Map.of(ITEM, relock));

        Gate.Result r = gate();

        assertFalse(failedWith(r, ErrorCode.GATE_ORACLE_CHANGED_WITHOUT_SPEC), r.failures.toString());
        assertTrue(
                r.concerns.stream().anyMatch(c -> c.code.equals(ErrorCode.GATE_RELOCKED.name())),
                r.concerns.toString());
    }
}
