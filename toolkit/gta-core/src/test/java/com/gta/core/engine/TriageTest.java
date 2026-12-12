package com.gta.core.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.gta.core.config.GtaPaths;
import com.gta.core.error.ErrorCode;
import com.gta.core.error.GtaException;
import com.gta.core.oracle.Lock;
import com.gta.core.plan.PlanItem;
import com.gta.core.run.TestRunnerFake;
import com.gta.core.spec.AnswerParser;
import com.gta.core.spec.SpecParser;
import com.gta.core.spec.SpecTestData;
import com.gta.core.state.ItemStatus;
import com.gta.core.state.StateStore;
import com.gta.core.state.WorkState;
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

/** Triage verdicts and human decisions on items (plan §5.3, §5.5). */
class TriageTest {
    static final String ITEM = "order.create/s01#component-01";

    @TempDir
    Path root;

    GtaPaths paths;
    StateStore store;
    EngineContext ctx;
    WorkState st;
    WorkState.ItemState s;

    private void git(String... args) {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        ProcessRunner.run(root, Duration.ofSeconds(30), Map.of(), cmd);
    }

    @BeforeEach
    void triagedItem() throws Exception {
        paths = new GtaPaths(root);
        store = new StateStore(paths);
        Files.writeString(root.resolve("pom.xml"), "<project/>\n");
        Files.createDirectories(paths.spec("order.create").getParent());
        Files.writeString(
                paths.spec("order.create"),
                SpecTestData.CREATE_ORDER.replace("status=draft", "status=approved rev=R2"));
        git("init", "-q");
        git("config", "user.email", "t@example.com");
        git("config", "user.name", "t");
        git("add", "-A");
        git("commit", "-qm", "init");
        store.savePlan(List.of(item("observed")));
        ctx = new EngineContext(root, new TestRunnerFake());
        st = new WorkState();
        st.session = new WorkState.Session();
        st.session.id = "s1";
        s = new WorkState.ItemState();
        s.id = ITEM;
        s.status = ItemStatus.TRIAGING;
        st.items.put(ITEM, s);
    }

    private static PlanItem item(String source) {
        PlanItem i = new PlanItem();
        i.id = ITEM;
        i.kind = "test";
        i.ref = "order.create/s01";
        i.flowId = "order.create";
        i.title = "valid order";
        i.testClass = "com.acme.order.OrderControllerIT";
        i.oracle.source = source;
        i.oracle.then = new ArrayList<>(List.of("201", "50.00"));
        return i;
    }

    private void failedWith(String message) {
        s.lastError = ItemWorkflow.lastError(s, ErrorCode.TEST_ASSERTION_FAILED, message);
    }

    // ------------------------------------------------------------------ triage verdicts

    @Test
    void shouldSendATestDefectBackToTheAuthorWithTheOracleLocked() {
        Map<String, Object> out = ctx.triage.applyTriage(st, item("observed"), s, "test-defect", "wrong JSON path");

        assertEquals(ItemStatus.REPAIRING, s.status);
        assertTrue(s.reason.startsWith("test defect: wrong JSON path"), s.reason);
        assertTrue(String.valueOf(out.get("result")).contains("oracle stays locked"));
    }

    @Test
    void shouldAllowOnlyWaitingChangesForAFlakyTest() {
        ctx.triage.applyTriage(st, item("observed"), s, "flaky", "awaits a fixed sleep");

        assertTrue(s.reason.startsWith("flaky: only waiting/synchronisation may change."), s.reason);
    }

    @Test
    void shouldGoToAHumanWhenRepairAttemptsAreUsedUp() {
        s.attempts = 1;

        ctx.triage.applyTriage(st, item("observed"), s, "test-defect", "still wrong");

        assertEquals(ItemStatus.NEEDS_HUMAN, s.status, "maxAttemptsPerItem is 2");
    }

    @Test
    void shouldGoToAHumanWhenTheSameFailureRepeatsAfterTriage() {
        ctx.config.budgets.maxAttemptsPerItem = 5;
        failedWith("expected 201 but was 500");
        failedWith("expected 201 but was 500");

        ctx.triage.applyTriage(st, item("observed"), s, "test-defect", "still wrong");

        assertEquals(ItemStatus.NEEDS_HUMAN, s.status, "the same error fingerprint twice in a row stops the item");
        assertTrue(s.reason.contains("twice in a row"), s.reason);
    }

    @Test
    void shouldRefuseAProductDefectOnAnExpectationNoHumanBacked() {
        GtaException e = assertThrows(
                GtaException.class,
                () -> ctx.triage.applyTriage(st, item("observed"), s, "product-defect", "looks wrong"));

        assertEquals(ErrorCode.USAGE_INVALID_ARGUMENT, e.code(), "an observed value cannot prove a defect");
    }

    @Test
    void shouldAskAHumanAboutADefectOnAConfirmedExpectation() {
        st.consecutiveFailures = 2;

        ctx.triage.applyTriage(st, item("confirmed"), s, "product-defect", "discount uses >");

        assertEquals(ItemStatus.NEEDS_HUMAN, s.status);
        assertTrue(s.reason.startsWith("defect:"));
        assertEquals(0, st.consecutiveFailures, "a finding is not an authoring failure");
        WorkState.Event asked = st.events.get(st.events.size() - 1);
        assertEquals(
                "ev.needs.defect", asked.key, "the reviewer's reason is already shown: the event asks, not repeats");
    }

    @Test
    void shouldAskAHumanForOtherVerdicts() {
        ctx.triage.applyTriage(st, item("observed"), s, "environment", "H2 lacks MERGE");

        assertEquals(ItemStatus.NEEDS_HUMAN, s.status);
        assertEquals("environment: H2 lacks MERGE", s.reason);
    }

    @Test
    void shouldAskAHumanAboutASpecErrorOnAHumanBackedExpectation() {
        ctx.triage.applyTriage(st, item("documented"), s, "spec-error", "docs are outdated");

        assertEquals(ItemStatus.NEEDS_HUMAN, s.status);
    }

    @Test
    void shouldCorrectAnObservedExpectationFromTheActualValue() throws Exception {
        failedWith("expected: <50.00> but was: <55.00>");
        s.lock = new Lock();
        s.lock.tokens = new ArrayList<>(List.of("201", "50.00"));
        s.lock.statements = new ArrayList<>(List.of("isEqualTo(201)", "value(50.00)"));

        Map<String, Object> out = ctx.triage.applyTriage(st, item("observed"), s, "spec-error", "tax is included");

        String spec = Files.readString(paths.spec("order.create"));
        assertTrue(spec.contains("the total is `55.00`"), spec);
        assertTrue(spec.contains("rev=R3"), "a corrected spec is a new revision");
        assertEquals(List.of("201", "55.00"), store.planItem(ITEM).oracle.then);
        assertEquals(List.of("201", "55.00"), s.lock.tokens);
        assertEquals(List.of("isEqualTo(201)"), s.lock.statements, "the old assertion is no longer locked");
        assertEquals(
                com.gta.core.spec.SpecParser.parse(paths.spec("order.create"))
                        .scenario("order.create/s01")
                        .orElseThrow()
                        .revision(),
                store.planItem(ITEM).scenarioRevision,
                "the plan follows the corrected scenario, so a plan sync does not see it as changed");
        assertEquals(ItemStatus.REPAIRING, s.status);
        assertTrue(st.pendingReview.get(0).contains("`50.00` → `55.00`"), "listed for re-confirmation");
        assertEquals(
                spec,
                ctx.git.show("HEAD", paths.rel(paths.spec("order.create"))).orElseThrow(),
                "committed, so the base holds the revision the item's oracle shard records");
        assertTrue(String.valueOf(out.get("result")).contains("order.create@R3"), out.toString());
        assertTrue(
                ctx.git.dirtyPaths().stream().noneMatch(p -> p.startsWith(".gta/specs/")),
                "gtaw commits its own spec correction, so the shard and the committed spec agree");
    }

    @Test
    void shouldReadAssertJMessagesToo() throws Exception {
        failedWith("expected: \"50.00\"\n but was: \"55.00\"\n");

        ctx.triage.applyTriage(st, item("observed"), s, "spec-error", "tax is included");

        assertTrue(Files.readString(paths.spec("order.create")).contains("`55.00`"));
    }

    @Test
    void shouldAskAHumanWhenTheActualValueCannotBeRead() {
        failedWith("NullPointerException");

        ctx.triage.applyTriage(st, item("observed"), s, "spec-error", "?");

        assertEquals(ItemStatus.NEEDS_HUMAN, s.status);
        assertTrue(s.reason.contains("could not be read"), s.reason);
    }

    // ------------------------------------------------------------------ human decisions

    private Map<String, Object> decide(String type, String letter) {
        s.status = ItemStatus.NEEDS_HUMAN;
        WorkState.Pending p = new WorkState.Pending();
        p.type = type;
        p.itemId = ITEM;
        p.recommended = "A";
        st.pending = p;
        return ctx.triage.applyDecision(st, p, AnswerParser.parse(letter), letter);
    }

    @Test
    void shouldTakeTheRecommendedOptionOnOk() {
        decide("defect", "OK");

        assertEquals("known-defect", s.intentOverride, "OK takes A, the recommended option");
        assertThrows(GtaException.class, () -> decide("defect", "OK, 2B"), "a decision takes one letter or OK");
    }

    @Test
    void shouldPinAConfirmedDefect() {
        s.attempts = 1;
        s.checks = 8;
        decide("defect", "A");

        assertEquals("known-defect", s.intentOverride);
        assertEquals(ItemStatus.PENDING, s.status);
        assertEquals(0, s.attempts, "pinning is a new task with its own attempts");
        assertEquals(0, s.checks, "and its own checks");
        assertTrue(Files.exists(paths.escalations().resolve("order.create__s01__component-01.md")));
    }

    @Test
    void shouldNotCountTheUnpinnedFailureOfAFirstPinAttemptAsARepeat() {
        ctx.config.budgets.maxAttemptsPerItem = 5;
        failedWith("expected 1 order but was 2");
        decide("defect", "A");
        failedWith("expected 1 order but was 2"); // the pin attempt still shows the confirmed failure
        s.status = ItemStatus.TRIAGING;

        ctx.triage.applyTriage(st, item("observed"), s, "test-defect", "@KnownDefect is missing");

        assertEquals(ItemStatus.REPAIRING, s.status, "pinning starts fresh: the author gets a repair");
        assertEquals(null, st.pending);
    }

    @Test
    void shouldSendTheSpecBackWhenTheHumanSaysTheExpectationIsWrong() throws Exception {
        decide("defect", "B");

        assertEquals(ItemStatus.CANCELLED, s.status);
        assertTrue(s.specSentBack, "the re-approved spec plans it again");
        assertTrue(st.specWork.get("order.create").needsRevision);
        assertTrue(SpecParser.parse(paths.spec("order.create")).status().equals("in-review"));
    }

    @Test
    void shouldRetryOrCancelAnEscalation() {
        s.attempts = 2;
        decide("defect", "C");
        assertEquals(ItemStatus.PENDING, s.status);
        assertEquals(0, s.attempts);

        decide("escalation", "A");
        assertEquals(ItemStatus.PENDING, s.status);

        decide("escalation", "B");
        assertEquals(ItemStatus.CANCELLED, s.status);
        assertEquals(3, st.newConfirmations.size(), "every human decision is recorded with its words");
    }

    @Test
    void shouldKeepTheConfirmedDefectsFingerprintWhenAnEscalatedPinIsRetried() {
        s.intentOverride = "known-defect";
        s.lastError = ItemWorkflow.lastError(s, ErrorCode.TEST_CODE_ERROR, "cannot find symbol KnownDefect");
        s.lastError.defectFingerprint = "a1b2c3d4e5f6";
        s.lastError.repeats = 2;

        decide("escalation", "A");

        assertEquals(ItemStatus.PENDING, s.status);
        assertEquals(
                "a1b2c3d4e5f6", s.lastError.defectFingerprint, "the retried pin still names the confirmed failure");
        assertEquals(0, s.lastError.repeats, "a retry is a fresh start: the same failure once more is not a repeat");
    }

    @Test
    void shouldRefuseALetterThatIsNotOffered() {
        assertThrows(GtaException.class, () -> decide("escalation", "C"));
        assertThrows(GtaException.class, () -> decide("naming-conflict", "D"));
        assertThrows(GtaException.class, () -> decide("escalation", "R1: 1A"));
    }

    @Test
    void shouldShareTheDeveloperFileForEveryItemThatWritesIntoIt() {
        PlanItem second = item("observed");
        second.id = "order.create/s02#component-01";
        second.ref = "order.create/s02";
        PlanItem elsewhere = item("observed");
        elsewhere.id = "order.create/s03#unit-01";
        elsewhere.testClass = "com.acme.order.OrderServiceTest";
        store.savePlan(List.of(item("observed"), second, elsewhere));
        for (PlanItem i : List.of(second, elsewhere)) {
            WorkState.ItemState other = new WorkState.ItemState();
            other.id = i.id;
            other.status = ItemStatus.PENDING;
            st.items.put(i.id, other);
        }

        decide("naming-conflict", "A");

        assertTrue(s.sharesDeveloperFile);
        assertTrue(
                st.items.get(second.id).sharesDeveloperFile,
                "the next item sees gta's tag in the file and is not asked, yet the developer's edits are still there");
        assertEquals(false, st.items.get(elsewhere.id).sharesDeveloperFile);
    }

    @Test
    void shouldCheckANamingConflictAgainWhenTheDeveloperMovedTheirFile() {
        Map<String, Object> out = decide("naming-conflict", "C");

        assertEquals(false, s.sharesDeveloperFile);
        assertTrue(String.valueOf(out.get("result")).contains("checked again"));
    }

    // ------------------------------------------------------------------ catching tests (plan §6, P3)

    private static PlanItem catching() {
        PlanItem i = item("observed");
        i.intent = "catching";
        return i;
    }

    @Test
    void shouldRefuseACatchThatFailsOnTheBaseToo() {
        s.onBase = "fails";

        GtaException e = assertThrows(
                GtaException.class, () -> ctx.triage.applyTriage(st, catching(), s, "product-defect", "looks broken"));

        assertEquals(ErrorCode.USAGE_INVALID_ARGUMENT, e.code(), "the change did not cause it: " + e.getMessage());
    }

    @Test
    void shouldSendACatchCandidateToAHumanWhateverItsOracleSource() {
        s.onBase = "passes";

        ctx.triage.applyTriage(st, catching(), s, "product-defect", "the change dropped the null check");

        assertEquals(ItemStatus.NEEDS_HUMAN, s.status, "an observed catching scenario can still be a catch");
        assertTrue(s.reason.startsWith("defect:"), "the human gets the defect decision: " + s.reason);
    }

    @Test
    void shouldLetAHumanJudgeASpecErrorOnACatchingTestInsteadOfCorrectingIt() throws Exception {
        String before = Files.readString(paths.spec("order.create"));
        failedWith("expected: <201> but was: <500>");

        ctx.triage.applyTriage(st, catching(), s, "spec-error", "the new code answers 500");

        assertEquals(ItemStatus.NEEDS_HUMAN, s.status);
        assertEquals(before, Files.readString(paths.spec("order.create")), "the THEN is not auto-corrected");
    }
}
