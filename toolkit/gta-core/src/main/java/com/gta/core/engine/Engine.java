package com.gta.core.engine;

import static com.gta.core.engine.NodeResults.answerNode;
import static com.gta.core.engine.NodeResults.done;
import static com.gta.core.engine.NodeResults.node;
import static com.gta.core.engine.NodeResults.result;

import com.gta.core.config.GtaConfig;
import com.gta.core.config.GtaPaths;
import com.gta.core.error.ErrorCode;
import com.gta.core.error.GtaException;
import com.gta.core.gate.Gate;
import com.gta.core.oracle.AssertionScanner;
import com.gta.core.oracle.OracleLock;
import com.gta.core.oracle.OracleShard;
import com.gta.core.plan.PlanItem;
import com.gta.core.profile.Profiler;
import com.gta.core.profile.ServiceProfile;
import com.gta.core.registry.CapabilityRegistry;
import com.gta.core.run.RunResult;
import com.gta.core.run.TestRunner;
import com.gta.core.spec.AnswerParser;
import com.gta.core.spec.Ref;
import com.gta.core.spec.Spec;
import com.gta.core.spec.SpecEditor;
import com.gta.core.spec.SpecParser;
import com.gta.core.state.StateStore;
import com.gta.core.state.WorkState;
import com.gta.core.util.Git;
import com.gta.core.util.Ids;
import com.gta.core.util.Json;
import com.gta.core.util.ProcessRunner;
import com.gta.core.util.WorkLock;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * The deterministic blueprint (plan §4.2): {@code next → dispatch → check* → submit}. This facade is the only public entry
 * point; it routes to {@link SpecWorkflow}, {@link ItemWorkflow}, {@link SessionEnd} and {@link SessionManager}, which do
 * every state change, test run, classification, lock and commit. Agents only write specs and tests and give verdicts.
 */
public final class Engine {
    /** How many flows the pick list shows, numbered from 1. */
    static final int PICK_LIST = 8;

    private final EngineContext ctx;
    private final GtaPaths paths;
    private final GtaConfig config;
    private final CapabilityRegistry registry;
    private final StateStore store;
    private final Git git;

    public Engine(Path root) {
        this(root, null);
    }

    /** For tests of gta: a fake {@link TestRunner} instead of Maven. */
    Engine(Path root, TestRunner runner) {
        this(new EngineContext(root, runner));
    }

    /** For tests of gta: a context they prepared, e.g. with a capability moved to a later phase. */
    Engine(EngineContext ctx) {
        this.ctx = ctx;
        this.paths = ctx.paths;
        this.config = ctx.config;
        this.registry = ctx.registry;
        this.store = ctx.store;
        this.git = ctx.git;
    }

    public Map<String, Object> next(String mode, String target, String base, boolean takeover) {
        return next(mode, target, base, takeover, null);
    }

    /** @param intent PR mode: the PR description, a documented intent for the analyst (plan §6) */
    public Map<String, Object> next(String mode, String target, String base, boolean takeover, String intent) {
        if ("spec".equals(mode)) {
            mode = "explain"; // `/gta spec` is what people type (plan §6); explain stays the mode's name in the state
        }
        git.requireRepo();
        try (WorkLock ignored = WorkLock.acquire(paths.lock())) {
            WorkState st = store.load();
            Map<String, Object> recovered = ctx.sessions.touchSession(st, takeover);
            boolean startPr = "pr".equals(mode) && target == null;
            boolean startService = ServiceMode.MODE.equals(mode) && target == null;
            // the flows an earlier pr run queued: a new pr run keeps the ones not done yet
            List<String> earlierPr = new ArrayList<>();
            if ("pr".equals(st.mode)) {
                if (st.activeFlow != null) {
                    earlierPr.add(st.activeFlow);
                }
                earlierPr.addAll(st.queue);
            }
            if (mode != null) {
                if (!ServiceMode.MODE.equals(mode)) {
                    st.parked.clear(); // only service mode asks parked decisions; their flows ask again when worked on
                }
                st.mode = mode;
            }
            String leaving = st.activeFlow;
            ServiceProfile profile = ensureProfile(target != null || startPr || startService);
            Map<String, Object> prScope = null;
            if ("incident".equals(mode)) {
                startIncident(st, profile, target, intent);
            } else if (target != null) {
                st.activeFlow = resolveTarget(target, profile);
                st.pending = null;
                st.queue.clear(); // one flow: what other modes queued or parked is asked again when they come back
                st.parked.clear();
            } else if (startService) {
                ServiceMode.start(st, profile);
            } else if (startPr) {
                prScope = ctx.pr.start(
                        st, profile, base == null ? ctx.sessionEnd.defaultBase() : base, intent, earlierPr);
            }
            if (leaving != null && !leaving.equals(st.activeFlow)) {
                ctx.sessions.leaveFlow(st, recovered);
            }
            Map<String, Object> out = prScope != null && st.activeFlow == null
                    ? done("No flow is affected by the changes since " + prScope.get("base"), null)
                    : step(st, profile, base);
            if (prScope != null) {
                out.put("pr", prScope);
            }
            if (List.of("analyze", "author", "review").contains(String.valueOf(out.get("node")))) {
                out.put("dispatch", config.dispatch); // subagent | inline: how the orchestrator runs the node
            }
            if (!recovered.isEmpty()) {
                out.put("recovered", recovered);
            }
            addDisplay(st, out);
            store.save(st);
            return out;
        }
    }

    /**
     * The status block for every node that reaches a person (plan §5.10): the orchestrator shows {@code display}
     * verbatim. Agent nodes get none: the person reads the block when gta stops for them or is done.
     */
    @SuppressWarnings("unchecked")
    private void addDisplay(WorkState st, Map<String, Object> out) {
        String node = String.valueOf(out.get("node"));
        Messages m = ctx.status.messages();
        String display;
        switch (node) {
            case "answer" -> {
                List<String> waiting = ServiceMode.waitingFlows(st);
                String needs = String.valueOf(out.get("prompt"))
                        + (waiting.isEmpty() ? "" : "\n\n" + m.t("parked.more", String.join(", ", waiting)));
                display = ctx.status.render(st, "state.waiting", needs, m.t("next.reply"));
            }
            case "escalate" ->
                display = ctx.status.render(st, "state.blocked", String.valueOf(out.get("message")), m.t("next.reply"));
            case "done" -> {
                if (out.get("candidates") instanceof List<?> c && !c.isEmpty()) {
                    List<Map<String, Object>> candidates = (List<Map<String, Object>>) c;
                    out.put("onOk", "./gtaw next --mode service"); // the recommendation: every flow, riskiest first
                    display = ctx.status.render(
                            st,
                            "state.waiting",
                            ctx.status.pick(candidates, ((Number) out.get("flowCount")).intValue()),
                            m.t("next.pick"));
                } else if (out.get("report") != null) {
                    display = ctx.status.render(st, "state.done", null, m.t("next.report", out.get("report")));
                } else {
                    display = ctx.status.render(st, "state.done", null, String.valueOf(out.get("message")));
                }
            }
            default -> {
                return;
            }
        }
        out.put("display", display);
    }

    /**
     * Incident mode (plan §6): the report is kept next to the flow's spec, so a scenario can cite it as documented, and
     * the analyst is briefed to add the reproducing scenario; an approved spec goes back to the analyst for it.
     */
    private void startIncident(WorkState st, ServiceProfile profile, String target, String report) {
        if (target == null || report == null || report.isBlank()) {
            throw new GtaException(
                    ErrorCode.USAGE_INVALID_ARGUMENT,
                    "--mode incident needs the flow (--target) and the incident report (--intent)",
                    "Run ./gtaw next --mode incident --target <flowId> --intent \"<what happened and what was expected>\"");
        }
        st.activeFlow = resolveTarget(target, profile);
        st.pending = null;
        st.incident = report.strip();
        Path incidents = paths.incidents(st.activeFlow);
        String previous;
        try {
            previous = Files.exists(incidents)
                    ? Files.readString(incidents, java.nio.charset.StandardCharsets.UTF_8)
                    : "# Incidents of " + st.activeFlow + "\n";
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        com.gta.core.util.AtomicFiles.write(
                incidents,
                previous + "\n## Incident " + java.time.LocalDate.now(java.time.ZoneOffset.UTC) + "\n\n" + st.incident
                        + "\n");
        if (Files.exists(paths.spec(st.activeFlow))) {
            st.specWork.computeIfAbsent(st.activeFlow, k -> new WorkState.SpecWork()).needsRevision = true;
        }
    }

    /**
     * The next node. In service mode a decision that waits for a person is parked while another queued flow can go
     * on (plan §6), so a person's time goes to the questions only once gta cannot go on without them.
     */
    private Map<String, Object> step(WorkState st, ServiceProfile profile, String base) {
        Map<String, Object> out = flowStep(st, profile, base);
        // a paused run parks nothing: the person is asked now
        while ("answer".equals(out.get("node"))
                && st.consecutiveFailures < config.budgets.maxConsecutiveFailures
                && ServiceMode.park(st)) {
            out = flowStep(st, profile, base);
        }
        return out;
    }

    /**
     * The active flow has nothing left to do: the next queued flow, else (service mode) a parked decision, else null.
     */
    private Map<String, Object> moveOn(WorkState st, ServiceProfile profile, String base) {
        String queued = PrMode.advance(st);
        if (queued == null) {
            if (ServiceMode.unpark(st)) {
                return answerNode(st.pending);
            }
            queued = PrMode.advance(st); // a flow whose parked decision the person settled through another flow
        }
        if (queued == null) {
            return null;
        }
        st.activeFlow = queued;
        return step(st, profile, base);
    }

    private Map<String, Object> flowStep(WorkState st, ServiceProfile profile, String base) {
        if (st.pending != null) {
            return answerNode(st.pending);
        }
        if (st.activeFlow == null) {
            Map<String, Object> other = moveOn(st, profile, base); // service mode goes on after an aborted flow
            return other != null ? other : chooseFlow(profile);
        }
        String flowId = st.activeFlow;
        Path specPath = paths.spec(flowId);
        ServiceProfile.EntryPoint entry = profile.entrypoints.stream()
                .filter(e -> e.flowId.equals(flowId))
                .findFirst()
                .orElse(null);
        WorkState.SpecWork sw = st.specWork.computeIfAbsent(flowId, k -> new WorkState.SpecWork());
        if (!Files.exists(specPath) && entry == null) {
            // guessing a capability would brief the analyst for the wrong kind of flow
            st.activeFlow = null;
            throw new GtaException(
                    ErrorCode.USAGE_UNKNOWN_FLOW,
                    "No entry point of " + flowId + " was found in the code",
                    "Run ./gtaw next without --target to list the detected flows. For a flow gta cannot detect, create "
                            + paths.rel(specPath) + " with a header naming its capability, then target it again");
        }
        String capability = Files.exists(specPath) ? SpecParser.parse(specPath).capability() : entry.capability;
        CapabilityRegistry.Capability cap = registry.capability(capability);
        boolean explainOnly = !cap.activeIn(CapabilityRegistry.effectivePhase(config.phase));

        if (!Files.exists(specPath)
                || sw.needsRevision
                || "draft".equals(SpecParser.parse(specPath).status())) {
            return ctx.specs.analyzeNode(st, sw, flowId, entry, capability, List.of());
        }
        Spec spec = SpecParser.parse(specPath);
        if ("approved".equals(spec.status())) {
            List<String> staleRefs = ctx.specs.staleRefs(spec);
            if (!staleRefs.isEmpty()) {
                ctx.specs.writeSpec(
                        specPath,
                        new SpecEditor(spec.text).setHeader("status", "stale").text());
                return ctx.specs.analyzeNode(
                        st,
                        sw,
                        flowId,
                        entry,
                        capability,
                        staleRefs.stream()
                                .map(r -> "ref changed since approval: " + r + " — re-check the affected scenarios")
                                .toList());
            }
        }
        if ("stale".equals(spec.status())) {
            return ctx.specs.analyzeNode(
                    st, sw, flowId, entry, capability, List.of("spec is stale: production code it references changed"));
        }
        if ("in-review".equals(spec.status())) {
            ctx.specs.snapshotIfMissing(flowId, spec);
            WorkState.Pending p = new WorkState.Pending();
            p.flowId = flowId;
            if (!spec.openQuestions().isEmpty()) {
                p.type = "answer";
                p.round = spec.questionRound == null ? spec.rev() : spec.questionRound;
                p.prompt = ctx.prompts.renderQuestions(spec, p.round);
            } else {
                p.type = "approve";
                p.rev = spec.rev();
                p.prompt = ctx.prompts.renderApproval(spec);
            }
            st.pending = p;
            return answerNode(p);
        }
        if (!"approved".equals(spec.status())) {
            Map<String, Object> other = moveOn(st, profile, base);
            if (other != null) {
                return other;
            }
            return done("Flow " + flowId + " is " + spec.status() + "; nothing to do", null);
        }
        if (explainOnly) {
            Map<String, Object> other = moveOn(st, profile, base); // PR and service mode go on to their next flow
            if (other != null) {
                return other; // the spec is the documentation; nothing to test in this phase
            }
            return done(
                    "Capability " + capability + " is explain-only in "
                            + CapabilityRegistry.effectivePhase(config.phase) + " (active from " + cap.since
                            + "). The approved spec is kept as documentation.",
                    null);
        }
        if ("explain".equals(st.mode)) {
            st.mode = "flow"; // explain turns into flow mode once the human approved the spec (plan §6)
        }
        List<PlanItem> flowItems = ctx.planSync.syncPlan(st, spec, profile);
        ItemWorkflow.Dispatch next = ctx.items.dispatch(st, spec, profile, flowItems);
        if (next.node() != null) {
            if ("escalate".equals(next.node().get("node")) && !st.parked.isEmpty()) {
                // the run is paused for the decisions parked in service mode: ask them now, this flow goes on after
                st.queue.add(0, flowId);
                if (ServiceMode.unpark(st)) {
                    return answerNode(st.pending);
                }
                st.queue.remove(0); // every parked decision was settled already
            }
            return next.node();
        }
        // a blocked flow has nothing left this session either; flow mode has no next flow, so it ends the session
        if (next.end() != ItemWorkflow.Dispatch.End.BUDGET) {
            Map<String, Object> other = moveOn(st, profile, base); // the next flow, in the same session
            if (other != null) {
                return other;
            }
        }
        return ctx.sessionEnd.finishSession(st, next.sessionOverReason(), base);
    }

    /** The flows in the order the pick list numbers them: riskiest first. */
    private static List<ServiceProfile.EntryPoint> ranked(ServiceProfile profile) {
        return profile.entrypoints.stream()
                .sorted(Comparator.comparingInt((ServiceProfile.EntryPoint e) -> -e.risk))
                .toList();
    }

    private Map<String, Object> chooseFlow(ServiceProfile profile) {
        List<Map<String, Object>> candidates = new ArrayList<>();
        ranked(profile).stream().limit(PICK_LIST).forEach(e -> {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("flowId", e.flowId);
            c.put("risk", e.risk);
            c.put("entry", e.ref + (e.httpMethod != null ? " (" + e.httpMethod + " " + e.path + ")" : ""));
            c.put(
                    "spec",
                    Files.exists(paths.spec(e.flowId))
                            ? SpecParser.parse(paths.spec(e.flowId)).status()
                            : "none");
            candidates.add(c);
        });
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(
                "message",
                "No flow selected. Show display; on OK run ./gtaw next --mode service (every flow, riskiest first),"
                        + " on a flow id ./gtaw next --mode flow --target <flowId>");
        extra.put("candidates", candidates);
        extra.put(
                "flowCount",
                profile.entrypoints.stream().map(e -> e.flowId).distinct().count());
        return node("done", extra);
    }

    public Map<String, Object> answer(String text) {
        try (WorkLock ignored = WorkLock.acquire(paths.lock())) {
            WorkState st = store.load();
            if (st.pending == null) {
                throw new GtaException(
                        ErrorCode.STATE_NOTHING_PENDING,
                        "Nothing is waiting for an answer",
                        "Run ./gtaw next; answers are only accepted while an 'answer' node is open");
            }
            WorkState.Pending p = st.pending;
            Map<String, Object> out = switch (p.type) {
                case "answer" -> ctx.specs.applyAnswers(st, p, AnswerParser.parse(text), text);
                case "approve" -> approvalOrChangeRequest(st, p, text);
                case "question" -> ctx.items.answerQuestion(st, p, text);
                case "defect", "escalation", "naming-conflict" ->
                    ctx.triage.applyDecision(st, p, AnswerParser.parse(text), text);
                default ->
                    throw new GtaException(
                            ErrorCode.INTERNAL_ERROR, "Unknown pending type " + p.type, "Run ./gtaw abort");
            };
            store.save(st);
            return out;
        }
    }

    /** Only an exact "approve flow@rev" approves; any other reply is the human asking for changes. */
    private Map<String, Object> approvalOrChangeRequest(WorkState st, WorkState.Pending p, String text) {
        if (AnswerParser.isPlainOk(text)) {
            // OK on an approval prompt approves exactly the revision the prompt showed (plan §5.10)
            return ctx.specs.applyApproval(st, p, new AnswerParser.Approval(p.flowId, p.rev), text);
        }
        AnswerParser.Parsed parsed;
        try {
            parsed = AnswerParser.parse(text);
        } catch (GtaException notAnApproval) {
            return ctx.specs.requestChanges(st, p, text);
        }
        return parsed instanceof AnswerParser.Approval
                ? ctx.specs.applyApproval(st, p, parsed, text)
                : ctx.specs.requestChanges(st, p, text);
    }

    /** Read-only: never moves or rewrites working-state files. */
    public Map<String, Object> status() {
        WorkState st = store.peek();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("session", st.session == null ? null : st.session.id);
        out.put("mode", st.mode);
        out.put("activeFlow", st.activeFlow);
        if (st.pending != null) {
            out.put("waitingForYou", st.pending.prompt);
        }
        List<Map<String, Object>> flows = new ArrayList<>();
        if (Files.isDirectory(paths.specs())) {
            try (Stream<Path> files = Files.walk(paths.specs())) {
                for (Path f : files.filter(p -> p.toString().endsWith(".spec.md"))
                        .sorted()
                        .toList()) {
                    Spec s = SpecParser.parse(f);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("flowId", s.flowId());
                    m.put("status", s.status());
                    m.put("rev", s.rev());
                    m.put("openQuestions", s.openQuestions().size());
                    flows.add(m);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        out.put("flows", flows);
        List<Map<String, Object>> items = new ArrayList<>();
        for (WorkState.ItemState s : st.items.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.id);
            m.put("status", s.status.id());
            m.put("attempts", s.attempts);
            if (s.reason != null) {
                m.put("reason", s.reason);
            }
            items.add(m);
        }
        out.put("items", items);
        if (!st.pendingReview.isEmpty()) {
            out.put("toReconfirm", st.pendingReview);
        }
        return out;
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }

    /**
     * Discards the working state of one flow, or of everything when {@code flowId} is null. Specs, shards, committed
     * tests, run evidence and the backups in {@code .gta/work/recover/} are kept.
     */
    public Map<String, Object> abort(String flowId) {
        try (WorkLock ignored = WorkLock.acquire(paths.lock())) {
            WorkState st = store.load();
            if (flowId == null) {
                store.save(new WorkState());
                Files.deleteIfExists(paths.plan());
                // brief numbers restart with the new state, so old briefs and snapshots would be misleading;
                // .gta/work/recover/ is kept: it may hold the only copy of files gtaw reverted or deleted
                for (Path dir : List.of(paths.briefs(), paths.snapshots())) {
                    deleteTree(dir);
                }
                return result(
                        "working state discarded; specs, shards, committed tests, run evidence and "
                                + paths.rel(paths.recover()) + " (backups of reverted files) are kept",
                        null);
            }
            List<PlanItem> plan = store.loadPlan();
            Set<String> removed = new HashSet<>();
            plan.stream().filter(i -> i.flowId.equals(flowId)).forEach(i -> {
                st.items.remove(i.id);
                removed.add(i.id);
            });
            plan.removeIf(i -> i.flowId.equals(flowId));
            store.savePlan(plan);
            st.specWork.remove(flowId);
            // another flow's copy of a decision about a removed item (a domain's seed) goes too
            Predicate<WorkState.Pending> gone = p -> flowId.equals(p.flowId) || removed.contains(p.itemId);
            if (st.pending != null && gone.test(st.pending)) {
                st.pending = null;
            }
            st.parked.removeIf(gone);
            st.queue.remove(flowId);
            if (flowId.equals(st.activeFlow)) {
                st.activeFlow = null;
            }
            store.save(st);
            return result("working state of " + flowId + " discarded", null);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Re-locks a committed oracle after an intended test change (human only). Works from the committed shard alone, so
     * it also runs on a fresh checkout without working state.
     */
    public Map<String, Object> relock(String itemId, String reason, String by) {
        if (!Ids.ITEM_ID.matcher(itemId).matches() || !itemId.contains("/") || itemId.contains("#foundation")) {
            throw new GtaException(
                    ErrorCode.USAGE_UNKNOWN_ITEM,
                    "Not a scenario item id: " + itemId,
                    "Use an id like order.create/s01#component-01");
        }
        String scenarioId = itemId.substring(0, itemId.indexOf('#'));
        String flowId = scenarioId.substring(0, scenarioId.indexOf('/'));
        try (WorkLock ignored = WorkLock.acquire(paths.lock())) {
            Path shardPath = paths.oracleShard(flowId);
            Map<String, OracleShard.Entry> shard = OracleShard.read(shardPath);
            OracleShard.Entry e = shard.get(itemId);
            if (e == null || e.testClass == null) {
                throw new GtaException(
                        ErrorCode.USAGE_UNKNOWN_ITEM,
                        "No committed oracle for " + itemId,
                        "Only committed (passed) items can be relocked");
            }
            // the expected values come from the spec, never from the old lock: change the THEN first, then relock
            Spec.Scenario scenario = SpecParser.parse(paths.spec(flowId))
                    .scenario(scenarioId)
                    .orElseThrow(() -> new GtaException(
                            ErrorCode.USAGE_UNKNOWN_ITEM,
                            "Scenario " + scenarioId + " is not in " + paths.rel(paths.spec(flowId)),
                            "Relock only scenarios of the current spec"));
            AssertionScanner.ScenarioOracle oracle =
                    AssertionScanner.scan(paths.testSource(e.testClass), scenarioId, paths.testResources());
            List<String> then = scenario.thenLiterals();
            List<String> missing = AssertionScanner.missingThenLiterals(then, oracle.tokens());
            if (!scenario.reviewerChecked() && !missing.isEmpty()) {
                throw new GtaException(
                        ErrorCode.POLICY_ORACLE_MISMATCH,
                        "The test does not assert the spec's expected values " + missing,
                        "Make the assertions match the THEN clauses of " + scenarioId
                                + " (or change the spec first), then relock");
            }
            e.tokens = new ArrayList<>(then);
            e.fingerprint = OracleLock.fingerprint(OracleLock.lockedStatements(oracle.assertionStatements(), e.tokens));
            e.scenarioRevision = scenario.revision();
            e.relockedBy = by;
            e.reason = reason;
            e.relockedAt = Instant.now().toString();
            OracleShard.write(shardPath, shard);
            // the item's working lock follows: a later repair is checked, and committed, against the relocked values
            WorkState st = store.load();
            WorkState.ItemState s = st.items.get(itemId);
            if (s != null && s.lock != null) {
                s.lock.tokens = new ArrayList<>(e.tokens);
                s.lock.statements = OracleLock.lockedStatements(oracle.assertionStatements(), e.tokens);
                s.lock.fingerprint = e.fingerprint;
                s.lock.watched = oracle.watchedHash();
                store.save(st);
            }
            return result(
                    "relocked " + itemId + " by " + by + " on " + e.tokens + "; commit " + paths.rel(shardPath)
                            + " so the PR shows it",
                    null);
        }
    }

    private ServiceProfile ensureProfile(boolean refresh) {
        if (!refresh && Files.exists(paths.profile())) {
            return Json.read(paths.profile(), ServiceProfile.class);
        }
        ServiceProfile p = Profiler.profile(
                paths, registry, config.build.basePackage, CapabilityRegistry.effectivePhase(config.phase));
        if ("off".equals(config.build.cucumber)) {
            p.cucumber = null; // the team keeps Cucumber to itself: gta writes JUnit tests (plan §7.10)
        }
        Json.writeAtomic(paths.profile(), p);
        Json.writeAtomic(paths.flowCatalog(), p.entrypoints);
        return p;
    }

    /**
     * The flow a person named (plan §6, naming a flow): a flowId, the number in the pick list, a source file or class,
     * {@code Class#method}, an endpoint ({@code POST /api/borrows} or its path), or a topic, queue or cron quoted in the
     * trigger. A name that fits several flows is never guessed: gtaw lists them, riskiest first.
     */
    static String resolveTarget(String target, ServiceProfile profile) {
        String t = target.strip().replace('\\', '/');
        boolean flowIdShaped = Ids.FLOW_ID.matcher(t).matches();
        if (flowIdShaped && profile.entrypoints.stream().anyMatch(e -> e.flowId.equals(t))) {
            return t;
        }
        List<ServiceProfile.EntryPoint> ranked = ranked(profile);
        if (t.matches("[0-9]{1,3}")) {
            int n = Integer.parseInt(t);
            if (n >= 1 && n <= Math.min(PICK_LIST, ranked.size())) {
                return ranked.get(n - 1).flowId;
            }
            throw new GtaException(
                    ErrorCode.USAGE_UNKNOWN_FLOW,
                    "The flow list has no number " + n,
                    "Run ./gtaw next without --target to see the numbered list");
        }
        List<String> hits = ranked.stream()
                .filter(e -> names(e, t))
                .map(e -> e.flowId)
                .distinct()
                .toList();
        if (hits.size() == 1) {
            return hits.get(0);
        }
        if (hits.isEmpty() && flowIdShaped) {
            return Ids.requireFlowId(t); // a flow with a spec but no detected entry point (plan §6)
        }
        if (hits.size() > 1) {
            throw new GtaException(
                    ErrorCode.USAGE_AMBIGUOUS_FLOW,
                    target + " fits " + hits.size() + " flows: " + String.join(", ", hits),
                    "Name one of them; " + hits.get(0) + " is the riskiest (recommended): ./gtaw next --target "
                            + hits.get(0));
        }
        throw new GtaException(
                ErrorCode.USAGE_UNKNOWN_FLOW,
                "No flow found for " + target,
                "Use a flowId like borrow.book, a number from the list, a class, a file or an endpoint"
                        + " (./gtaw next without --target lists the flows)");
    }

    /** Whether the person's text names this entry point (see {@link #resolveTarget}). */
    static boolean names(ServiceProfile.EntryPoint e, String t) {
        Optional<Ref> ref = Ref.parse(e.ref);
        if (ref.isPresent()) {
            Ref r = ref.get();
            String simple = r.simpleName();
            if (t.endsWith(r.sourcePath())
                    || t.equals(simple + ".java")
                    || t.endsWith("/" + simple + ".java")
                    || t.equals(simple)) {
                return true;
            }
            if (r.member() != null && (t.equals(simple + "#" + r.member()) || t.equals(r.member()))) {
                return true;
            }
            if (!r.isCode() && (r.target().endsWith(t) || t.endsWith(r.target()))) {
                return true; // a migration script or BPMN file
            }
        }
        if (e.path != null) {
            for (String path : e.path.split(" \\| ")) { // a handler mapped to several paths
                if (t.equals(path) || (e.httpMethod != null && t.equalsIgnoreCase(e.httpMethod + " " + path))) {
                    return true;
                }
            }
        }
        return e.trigger != null && e.trigger.contains("\"" + t + "\""); // a topic, queue or cron
    }

    // ------------------------------------------------------------------ delegated to the workflows

    public Map<String, Object> submitSpec(String flowId, String token) {
        return ctx.specs.submitSpec(flowId, token);
    }

    public Map<String, Object> check(String itemId, String token) {
        return ctx.items.check(itemId, token);
    }

    public Map<String, Object> submitItem(String itemId, String token) {
        return ctx.items.submitItem(itemId, token);
    }

    /**
     * {@code gtaw note} ({@code /gta note}, plan §5.10): a person tells gta something about the service. The note is
     * appended to {@code .gta/notes.md} and committed by gtaw; analysts cite it as {@code source=documented}.
     */
    public Map<String, Object> note(String text) {
        if (text == null || text.isBlank()) {
            throw new GtaException(
                    ErrorCode.USAGE_INVALID_ARGUMENT,
                    "The note is empty",
                    "Run ./gtaw note \"<what gta should know, e.g. 'refunds over 1000 need a manager'>\"");
        }
        git.requireRepo();
        try (WorkLock ignored = WorkLock.acquire(paths.lock())) {
            Path notes = paths.notes();
            String previous;
            try {
                previous = Files.exists(notes)
                        ? Files.readString(notes, java.nio.charset.StandardCharsets.UTF_8)
                        : "# Notes for gta\n\nWhat people told gta about this service. Specs cite them as documented.\n";
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            ProcessRunner.Result who = ProcessRunner.run(paths.root(), ProcessRunner.cmd("git", "config", "user.name"));
            String author = who.ok() && !who.output().isBlank() ? who.output().strip() : "unknown";
            String entry = "\n## " + java.time.LocalDate.now(java.time.ZoneOffset.UTC) + " · " + author + "\n\n"
                    + text.strip() + "\n";
            com.gta.core.util.AtomicFiles.write(notes, previous.stripTrailing() + "\n" + entry);
            String rel = paths.rel(notes);
            Optional<String> sha = ctx.commit(List.of(rel), "gta: note from " + author);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("result", "note added to " + rel);
            sha.ifPresent(c -> out.put("commit", c));
            return out;
        }
    }

    /** {@code gtaw submit --question}: the test author asks a person instead of guessing (plan §5.10). */
    public Map<String, Object> submitQuestion(String itemId, String token, String question, String recommended) {
        return ctx.items.submitQuestion(itemId, token, question, recommended);
    }

    public Map<String, Object> submitReview(String itemId, String token, String verdict, String reason) {
        return ctx.items.submitReview(itemId, token, verdict, reason);
    }

    public Map<String, Object> verify(boolean newOnly) {
        return ctx.sessionEnd.verify(newOnly);
    }

    public Map<String, Object> verify(boolean newOnly, String itemId) {
        return ctx.sessionEnd.verify(newOnly, itemId);
    }

    /** {@code gtaw cases}: the test case ledgers (plan §10.6); {@code rebuild} creates them from the approved specs. */
    public Map<String, Object> cases(boolean rebuild) {
        return rebuild ? ctx.cases.rebuild() : ctx.cases.overview();
    }

    /** {@code gtaw cases confirm-retired}: deletes the tests of retired cases a human confirmed. */
    public Map<String, Object> confirmRetired(List<String> ids, boolean all) {
        return ctx.cases.confirmRetired(ids, all);
    }

    /** {@code gtaw impact --base <ref>}: cases whose code changed need review; returns the regression scope. */
    public Map<String, Object> impact(String base) {
        git.requireRepo();
        return ctx.cases.impact(base == null ? ctx.sessionEnd.defaultBase() : base);
    }

    /** {@code gtaw mutate --changed}: PIT on the classes changed since {@code base}, counted on the changed lines. */
    public Map<String, Object> mutateChanged(String base) {
        git.requireRepo();
        try (WorkLock ignored = WorkLock.acquire(paths.lock())) {
            return new com.gta.core.run.MutationRunner(ctx.paths, ctx.config)
                    .changed(base == null ? ctx.sessionEnd.defaultBase() : base);
        }
    }

    /** Runs the tests and writes .gta/work: under the work lock like every run (plan §5.8). */
    public Gate.Result gate(String base, List<Path> reportDirs) {
        try (WorkLock ignored = WorkLock.acquire(paths.lock())) {
            return ctx.sessionEnd.gate(base, reportDirs);
        }
    }

    public String report(String format) {
        return ctx.sessionEnd.report(format);
    }

    /** {@code gtaw run}: the seed tests (smoke) or the gta tests a tag expression selects (plan §9.5). */
    public RunResult runTests(boolean smoke, String tags) {
        try (WorkLock ignored = WorkLock.acquire(paths.lock())) {
            return ctx.runs.runTests(smoke, tags);
        }
    }
}
