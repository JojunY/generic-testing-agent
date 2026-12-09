package com.gta.core.engine;

import static com.gta.core.engine.NodeResults.done;

import com.gta.core.change.ChangeChecker;
import com.gta.core.config.GtaConfig;
import com.gta.core.config.GtaPaths;
import com.gta.core.error.ErrorCode;
import com.gta.core.error.GtaException;
import com.gta.core.gate.Gate;
import com.gta.core.plan.PlanItem;
import com.gta.core.report.CaseLedger;
import com.gta.core.report.Reporter;
import com.gta.core.run.MavenRunner;
import com.gta.core.run.RunResult;
import com.gta.core.run.SurefireReportParser;
import com.gta.core.run.TestOutcome;
import com.gta.core.state.ItemStatus;
import com.gta.core.state.StateStore;
import com.gta.core.state.WorkState;
import com.gta.core.util.AtomicFiles;
import com.gta.core.util.Git;
import com.gta.core.util.Ids;
import com.gta.core.util.Json;
import com.gta.core.util.ProcessRunner;
import com.gta.core.util.WorkLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Session end (plan §8): stability runs, the base-anchored gate and the report / PR comment. */
final class SessionEnd {
    private final EngineContext ctx;
    private final GtaPaths paths;
    private final GtaConfig config;
    private final StateStore store;
    private final Git git;
    /** The test outcomes of the last gate run; the session end records them in the case ledgers. */
    private List<TestOutcome> lastCases = List.of();

    SessionEnd(EngineContext ctx) {
        this.ctx = ctx;
        this.paths = ctx.paths;
        this.config = ctx.config;
        this.store = ctx.store;
        this.git = ctx.git;
    }

    Map<String, Object> finishSession(WorkState st, String why, String base) {
        Map<String, Object> more = new LinkedHashMap<>();
        List<String> unstable = new ArrayList<>();
        if (!st.sessionPassed.isEmpty()) {
            Map<String, Object> verify = verifyInternal(st, st.sessionPassed);
            more.put("verify", verify);
            if (verify.get("unstable") instanceof List<?> u) {
                u.forEach(x -> unstable.add(String.valueOf(x)));
            }
        } else {
            // the gate reads this file: an earlier session's unstable tests must not fail this one
            Json.writeAtomic(paths.verifyLatest(), Map.of("unstable", List.of()));
        }
        String baseRef = base != null ? base : defaultBase();
        Gate.Result gate = gateInternal(baseRef, List.of());
        releaseFixedDefects(st, lastCases);
        Map<String, Object> ledgers = ctx.cases.afterSession(lastCases, unstable);
        String runId = Ids.newRunId(git.head());
        Path dir = paths.runs().resolve(runId);
        List<PlanItem> plan = store.loadPlan();
        Reporter reporter = new Reporter(paths);
        @SuppressWarnings("unchecked")
        List<CaseLedger.Change> changes = (List<CaseLedger.Change>) ledgers.get("changes");
        String report =
                reporter.markdown(st, plan, gate, false) + CaseLedgers.reportSection(changes, ctx.cases.retired());
        // the report is the session's audit trail: tracked, next to nothing temporary (plan §10.1)
        Path reportFile = paths.reports().resolve(LocalDate.now(ZoneOffset.UTC) + "-" + st.session.id + ".md");
        AtomicFiles.write(reportFile, report);
        AtomicFiles.write(dir.resolve("pr-comment.md"), reporter.markdown(st, plan, gate, true));
        Json.writeAtomic(dir.resolve("gate.json"), gate);
        @SuppressWarnings("unchecked")
        List<String> files = new ArrayList<>((List<String>) ledgers.get("paths"));
        files.add(paths.rel(reportFile));
        if (Files.exists(paths.lessons())) {
            files.add(paths.rel(paths.lessons()));
        }
        ctx.commit(files.stream().distinct().toList(), "docs(gta): session report " + st.session.id);
        st.sessionEnded = true;
        recordGateCheck(st, gate);
        st.event(false, "ev.session.ended", gate.decision);
        more.put("gate", gate.decision);
        more.put("report", paths.rel(reportFile));
        more.put("prComment", paths.rel(dir.resolve("pr-comment.md")));
        return done(why, more);
    }

    /**
     * The status block's line for the gate (plan §8) says how many locked scenarios it checked: on a first session the
     * base branch has none yet, and the line must not claim more than the gate did.
     */
    static void recordGateCheck(WorkState st, Gate.Result gate) {
        switch (gate.checkedScenarios) {
            case 0 -> st.event(true, "chk.gate.none", gate.decision);
            case 1 -> st.event(true, "chk.gate.one", gate.decision);
            default -> st.event(true, "chk.gate", String.valueOf(gate.checkedScenarios), gate.decision);
        }
    }

    /**
     * plan §5.4 {@code defect-found → passed}: the pin was removed (its test reports {@code passed}, not
     * {@code known-defect}) and the test passes, so the defect is fixed and the test now guards the fix.
     */
    void releaseFixedDefects(WorkState st, List<TestOutcome> cases) {
        List<PlanItem> plan = store.loadPlan();
        for (PlanItem item : plan) {
            WorkState.ItemState s = st.items.get(item.id);
            if (s == null || s.status != ItemStatus.DEFECT_FOUND || item.isFoundation()) {
                continue;
            }
            List<TestOutcome> mine =
                    cases.stream().filter(c -> item.ref.equals(c.scenarioId())).toList();
            if (mine.isEmpty() || !mine.stream().allMatch(c -> "passed".equals(c.outcome))) {
                continue;
            }
            item.intent = "hardening";
            s.intentOverride = null;
            store.savePlan(plan);
            st.move(s, ItemStatus.PASSED);
            ctx.committer.commitItem(st, item, s, Ids.newRunId(git.head()), "defect fixed " + item.ref);
            st.event(false, "ev.defect.fixed", item.ref);
        }
    }

    public Map<String, Object> verify(boolean newOnly) {
        return verify(newOnly, null);
    }

    /** @param itemId verify only this item (it must have passed); null for the session's or all passed items */
    public Map<String, Object> verify(boolean newOnly, String itemId) {
        try (WorkLock ignored = WorkLock.acquire(paths.lock())) {
            WorkState st = store.load();
            if (itemId != null) {
                WorkState.ItemState s = st.items.get(itemId);
                if (s == null || s.status != ItemStatus.PASSED) {
                    throw new GtaException(
                            ErrorCode.USAGE_UNKNOWN_ITEM,
                            itemId + " is not a passed item",
                            "Run ./gtaw status to see the items and their states");
                }
                Map<String, Object> out = verifyInternal(st, new ArrayList<>(List.of(itemId)));
                store.save(st);
                return out;
            }
            List<String> ids = newOnly
                    ? st.sessionPassed
                    : st.items.values().stream()
                            .filter(i -> i.status == ItemStatus.PASSED)
                            .map(i -> i.id)
                            .toList();
            Map<String, Object> out = verifyInternal(st, new ArrayList<>(ids));
            store.save(st);
            return out;
        }
    }

    /** The can-fail check applies to unit and slice tests (plan §5.6 item 5); integration tests are too slow for PIT. */
    static final Set<String> CAN_FAIL_LAYERS = Set.of("unit", "slice");

    /**
     * Mutates the methods the scenario's requirement cites and runs the item's test against them. A test none of
     * whose mutants it kills goes back to the author; PIT being unavailable is reported, never held against the item.
     */
    private String canFail(WorkState st, PlanItem item) {
        Map<String, Set<String>> methods = new LinkedHashMap<>();
        try {
            com.gta.core.spec.Spec spec = com.gta.core.spec.SpecParser.parse(paths.spec(item.flowId));
            spec.scenario(item.ref)
                    .flatMap(spec::requirementOf)
                    .ifPresent(r -> r.refs().stream()
                            .map(com.gta.core.spec.Ref::parse)
                            .flatMap(java.util.Optional::stream)
                            .filter(ref -> ref.isCode() && ref.member() != null)
                            .forEach(ref -> methods.computeIfAbsent(ref.target(), k -> new LinkedHashSet<>())
                                    .add(ref.member())));
        } catch (GtaException e) {
            return "n/a: " + e.getMessage();
        }
        com.gta.core.run.MutationRunner.CanFail result;
        try {
            result = new com.gta.core.run.MutationRunner(paths, config)
                    .canFail(item.id, item.ref, methods, item.testClass);
        } catch (GtaException e) {
            return "n/a: " + e.getMessage(); // e.g. no network for PIT: the item keeps its result
        }
        if (com.gta.core.run.MutationRunner.CanFail.SURVIVED.equals(result.verdict())) {
            WorkState.ItemState s = st.items.get(item.id);
            if (s != null && s.status == ItemStatus.PASSED) {
                s.lastError = ItemWorkflow.lastError(s, ErrorCode.POLICY_TEST_CANNOT_FAIL, result.detail());
                com.gta.core.state.Lessons.record(
                        paths,
                        "can-fail",
                        item.capability + " " + item.layer + " test",
                        "a test passed whatever the code did; assert what the code under test does, not a value the"
                                + " test computes itself");
                s.reason = "can-fail: " + result.detail()
                        + "; assert what the code under test does, not a value the test computes itself";
                s.baseline = new ChangeChecker(paths).capture(); // the item is committed: its scope starts now
                s.attempts = 0;
                s.checks = 0; // reopening a passed item is a new task with its own budget
                st.move(s, ItemStatus.REPAIRING);
            }
        }
        return result.verdict() + ": " + result.detail();
    }

    Map<String, Object> verifyInternal(WorkState st, List<String> ids) {
        List<String> unstable = new ArrayList<>();
        Map<String, String> canFail = new LinkedHashMap<>();
        Set<String> classesDone = new LinkedHashSet<>();
        for (String id : ids) {
            PlanItem item;
            try {
                item = store.planItem(id);
            } catch (GtaException e) {
                continue;
            }
            if (item.isFoundation() || !classesDone.add(item.testClass + "|" + item.ref)) {
                continue;
            }
            for (int i = 0; i < config.qualityGates.stabilityRepeat; i++) {
                RunResult r = ctx.runs.runItem(Ids.newRunId(git.head()), item, i == 0, true);
                if (r.timedOut || !r.allPassed()) {
                    unstable.add(id);
                    WorkState.ItemState s = st.items.get(id);
                    if (s != null && s.status == ItemStatus.PASSED) {
                        s.lastError = ItemWorkflow.lastError(
                                s,
                                ErrorCode.TEST_ASSERTION_FAILED,
                                "unstable under pass^k / " + MavenRunner.stabilityVariantLabel(config.qualityGates)
                                        + " / random order");
                        s.verdict = "flaky";
                        s.baseline = new ChangeChecker(paths).capture(); // the item is committed: its scope starts now
                        s.attempts = 0;
                        s.checks = 0; // reopening a passed item is a new task with its own budget
                        st.move(s, ItemStatus.TRIAGING);
                    }
                    break;
                }
            }
            if (!unstable.contains(id) && CAN_FAIL_LAYERS.contains(item.layer)) {
                canFail.put(id, canFail(st, item));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("checked", classesDone.size());
        out.put("canFail", canFail);
        out.put("repeat", config.qualityGates.stabilityRepeat);
        out.put("unstable", unstable);
        Json.writeAtomic(paths.verifyLatest(), out);
        return out;
    }

    public Gate.Result gate(String base, List<Path> reportDirs) {
        return gateInternal(base == null ? defaultBase() : base, reportDirs);
    }

    @SuppressWarnings("unchecked")
    Gate.Result gateInternal(String base, List<Path> reportDirs) {
        List<TestOutcome> cases;
        lastCases = List.of();
        if (reportDirs == null || reportDirs.isEmpty()) {
            cases = ctx.runs.runAll().cases;
        } else {
            cases = SurefireReportParser.parse(reportDirs, paths.gtaResults());
        }
        List<String> unstable = new ArrayList<>();
        Path verify = paths.verifyLatest();
        if (Files.exists(verify)) {
            Map<String, Object> v = Json.read(verify, Map.class);
            Object u = v.get("unstable");
            if (u instanceof List<?> list) {
                list.forEach(x -> unstable.add(String.valueOf(x)));
            }
        }
        lastCases = cases;
        Gate.Result r = new Gate(paths, config).evaluate(base, cases, unstable, mutationStrength(base));
        Json.writeAtomic(paths.gateLatest(), r);
        return r;
    }

    /** Only in enforced mode: PIT is slow, and advisory strength is reported by {@code gtaw mutate} (plan §10.5). */
    private Double mutationStrength(String base) {
        if (!"enforced".equals(config.qualityGates.mutation.mode)) {
            return null;
        }
        Map<String, Object> m = new com.gta.core.run.MutationRunner(paths, config).changed(base);
        long covered = m.get("covered") instanceof Number n ? n.longValue() : 0;
        long killed = m.get("killed") instanceof Number n ? n.longValue() : 0;
        return covered == 0 ? null : (double) killed / covered;
    }

    /** Read-only: never moves or rewrites working-state files. */
    public String report(String format) {
        WorkState st = store.peek();
        Gate.Result gate = null;
        Path latest = paths.gateLatest();
        if (Files.exists(latest)) {
            gate = Json.read(latest, Gate.Result.class);
        }
        return new Reporter(paths).markdown(st, store.peekPlan(), gate, "pr-comment".equals(format));
    }

    String defaultBase() {
        for (String ref : List.of("origin/main", "origin/master", "main", "master")) {
            if (ProcessRunner.run(paths.root(), ProcessRunner.cmd("git", "rev-parse", "--verify", "--quiet", ref))
                    .ok()) {
                return ref;
            }
        }
        return "HEAD";
    }
}
