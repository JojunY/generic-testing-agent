package com.gta.core.engine;

import static com.gta.core.engine.NodeResults.answerNode;
import static com.gta.core.engine.NodeResults.firstLines;
import static com.gta.core.engine.NodeResults.node;
import static com.gta.core.engine.NodeResults.oneLine;
import static com.gta.core.engine.NodeResults.result;

import com.gta.core.brief.BriefWriter;
import com.gta.core.change.ChangeChecker;
import com.gta.core.config.GtaConfig;
import com.gta.core.config.GtaPaths;
import com.gta.core.error.ErrorCode;
import com.gta.core.error.GtaException;
import com.gta.core.oracle.AssertionScanner;
import com.gta.core.oracle.OracleLock;
import com.gta.core.plan.PlanItem;
import com.gta.core.profile.ServiceProfile;
import com.gta.core.run.FailureClassifier;
import com.gta.core.run.RunResult;
import com.gta.core.run.TestOutcome;
import com.gta.core.spec.AnswerParser;
import com.gta.core.spec.Spec;
import com.gta.core.spec.SpecParser;
import com.gta.core.state.ItemStatus;
import com.gta.core.state.StateStore;
import com.gta.core.state.WorkState;
import com.gta.core.util.Git;
import com.gta.core.util.Ids;
import com.gta.core.util.ProcessRunner;
import com.gta.core.util.WorkLock;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Item lifecycle (plan §5): dispatch, check, submit and oracle review. Triage, commits and plan sync are their own classes. */
final class ItemWorkflow {
    private final EngineContext ctx;
    private final GtaPaths paths;
    private final GtaConfig config;
    private final StateStore store;
    private final Git git;
    private final BriefWriter briefs;

    ItemWorkflow(EngineContext ctx) {
        this.ctx = ctx;
        this.paths = ctx.paths;
        this.config = ctx.config;
        this.store = ctx.store;
        this.git = ctx.git;
        this.briefs = ctx.briefs;
    }

    /**
     * The next node for the items of one flow, or why nothing is left for this session ({@code end}); the engine then
     * moves to another flow or runs the session end. Keeping that decision out of here keeps this class independent of
     * {@link SessionEnd}.
     */
    record Dispatch(Map<String, Object> node, End end, String sessionOverReason) {
        /** Why the items of a flow have nothing left for this session. */
        enum End {
            /** every item of the flow is done */
            FLOW_DONE,
            /** the remaining items wait on dependencies that did not pass */
            FLOW_BLOCKED,
            /** the session's item budget is spent */
            BUDGET
        }

        static Dispatch of(Map<String, Object> node) {
            return new Dispatch(node, null, null);
        }

        static Dispatch sessionOver(End end, String reason) {
            return new Dispatch(null, end, reason);
        }
    }

    Dispatch dispatch(WorkState st, Spec spec, ServiceProfile profile, List<PlanItem> items) {
        // pause the run, but never before the person has been asked about the items that wait for them
        boolean decisionWaiting = items.stream().anyMatch(i -> st.items.get(i.id).status == ItemStatus.NEEDS_HUMAN);
        if (st.consecutiveFailures >= config.budgets.maxConsecutiveFailures
                && st.parked.isEmpty()
                && st.items.values().stream().noneMatch(s -> s.status == ItemStatus.NEEDS_HUMAN)) {
            // the items that paused the run are gone undecided (abort --flow, a replan): nothing is left to resolve
            st.consecutiveFailures = 0;
        }
        if (st.consecutiveFailures >= config.budgets.maxConsecutiveFailures && !decisionWaiting) {
            return Dispatch.of(
                    node(
                            "escalate",
                            Map.of(
                                    "message",
                                    st.consecutiveFailures
                                            + " items in a row needed a human; the run is paused. Resolve them (see ./gtaw status), then run /gta again.")));
        }
        for (PlanItem item : items) {
            WorkState.ItemState s = st.items.get(item.id);
            switch (s.status) {
                case AUTHORING, REPAIRING -> {
                    Dispatch reasked = askOpenQuestion(st, s, item);
                    if (reasked != null) {
                        return reasked;
                    }
                    // every brief gets its own token: items adopted after a rebuild have none, and a re-issued
                    // brief must invalidate the previous one
                    st.seq++;
                    s.token = BriefWriter.token(st.session.id, st.seq);
                    Path brief = briefs.author(st.seq, s, item, spec, profile);
                    return Dispatch.of(authorNode(item, s, brief));
                }
                case TRIAGING -> {
                    return Dispatch.of(reviewNode(st, s, item, spec, "triage"));
                }
                case REVIEWING -> {
                    return Dispatch.of(reviewNode(st, s, item, spec, "oracle-review"));
                }
                case NEEDS_HUMAN -> {
                    st.pending = ctx.prompts.humanDecision(s, item);
                    return Dispatch.of(answerNode(st.pending));
                }
                case VERIFYING -> {
                    // rebuilt after a lost work dir: verify the existing test first
                    return Dispatch.of(submitInternal(st, item, s, true));
                }
                default -> {
                    // terminal or pending: handled below
                }
            }
        }
        if (st.itemsThisSession >= config.budgets.maxItemsPerSession) {
            return Dispatch.sessionOver(
                    Dispatch.End.BUDGET,
                    "session budget reached (" + st.itemsThisSession + " items); run /gta again to continue");
        }
        PlanItem conflict = null;
        for (PlanItem item : items) {
            WorkState.ItemState s = st.items.get(item.id);
            if (s.status != ItemStatus.PENDING) {
                continue;
            }
            boolean depsOk = item.dependsOn.stream()
                    .allMatch(d -> st.items.containsKey(d) && st.items.get(d).status == ItemStatus.PASSED);
            if (!depsOk) {
                continue;
            }
            if (!s.sharesDeveloperFile && takenByDeveloper(item)) {
                // never decide for the developer: ask once the items without a conflict are done (plan §9.3)
                if (conflict == null) {
                    conflict = item;
                }
                continue;
            }
            s.baseline = new ChangeChecker(paths).capture();
            st.move(s, ItemStatus.AUTHORING);
            Dispatch reasked = askOpenQuestion(st, s, item);
            if (reasked != null) {
                return reasked;
            }
            st.seq++;
            s.token = BriefWriter.token(st.session.id, st.seq);
            Path brief = briefs.author(st.seq, s, item, spec, profile);
            return Dispatch.of(authorNode(item, s, brief));
        }
        if (conflict != null) {
            st.pending = ctx.prompts.namingConflict(conflict, conflictFile(conflict), lastAuthor(conflict));
            return Dispatch.of(NodeResults.answerNode(st.pending));
        }
        boolean blocked =
                items.stream().anyMatch(i -> !st.items.get(i.id).status.terminal());
        return blocked
                ? Dispatch.sessionOver(
                        Dispatch.End.FLOW_BLOCKED, "remaining items are blocked by dependencies that did not pass")
                : Dispatch.sessionOver(Dispatch.End.FLOW_DONE, "all items of " + spec.flowId() + " are done");
    }

    private static final Pattern GTA_TAG = Pattern.compile("@Tag\\(\\s*\"gta\"\\s*\\)");

    /** The item's test class exists and is not a gta test (no {@code @Tag("gta")}): a developer owns that name. */
    boolean takenByDeveloper(PlanItem item) {
        if (item.feature != null) {
            // a Cucumber item: the feature is gta's when it carries @gta (gtaw keeps that tag); before gta wrote it, a
            // developer's class at the steps' name is the conflict
            Path feature = paths.root().resolve(item.feature);
            try {
                return Files.isRegularFile(feature)
                        ? !Files.readString(feature, StandardCharsets.UTF_8).contains("@gta")
                        : Files.isRegularFile(paths.testSource(item.steps));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        Path test = paths.testSource(item.testClass);
        if (!Files.isRegularFile(test)) {
            return false;
        }
        try {
            return !GTA_TAG.matcher(Files.readString(test, StandardCharsets.UTF_8))
                    .find();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The file a naming conflict is about: the test class, or a Cucumber item's feature (or its steps class). */
    String conflictFile(PlanItem item) {
        if (item.feature != null) {
            return Files.isRegularFile(paths.root().resolve(item.feature))
                    ? item.feature
                    : paths.testSourceRel(item.steps);
        }
        return paths.testSourceRel(item.testClass);
    }

    private String lastAuthor(PlanItem item) {
        ProcessRunner.Result r = ProcessRunner.run(
                paths.root(), ProcessRunner.cmd("git", "log", "-1", "--format=%an", "--", conflictFile(item)));
        return r.ok() && !r.output().isBlank() ? r.output().strip() : "not committed yet";
    }

    Map<String, Object> authorNode(PlanItem item, WorkState.ItemState s, Path brief) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("itemId", item.id);
        extra.put("agent", "gta-test-author");
        extra.put("brief", paths.rel(brief));
        extra.put("token", s.token);
        extra.put("status", s.status.id());
        return node("author", extra);
    }

    /** The refs of the requirement a scenario belongs to: the code its test exercises. */
    List<String> requirementRefs(PlanItem item) {
        Path specPath = paths.spec(item.flowId);
        if (!Files.exists(specPath)) {
            return List.of();
        }
        for (Spec.Requirement r : SpecParser.parse(specPath).requirements) {
            if (r.scenarios.stream().anyMatch(sc -> item.ref.equals(sc.id()))) {
                return r.refs();
            }
        }
        return List.of();
    }

    /** What the assessor of a failing catching test needs (plan §6): the base run, the PR intent, the rules. */
    static String catchingDetails(WorkState st, WorkState.ItemState s) {
        String base = st.prBase == null ? "the base" : "`" + st.prBase + "`";
        String onBase = switch (String.valueOf(s.onBase)) {
            case "passes" -> "On " + base + " this test passes, so the change made it fail: a catch candidate.";
            case "new" ->
                "The code this scenario cites is new on this branch (not on " + base
                        + "), so there is no earlier behaviour to compare with: judge it from the spec and the PR.";
            case "fails" ->
                "On " + base + " this test fails too: the failure predates the change, so it is not a catch"
                        + " and gtaw refuses `product-defect` (report a pre-existing defect with `/gta incident`).";
            default -> "gtaw could not run it on " + base + " (new code or new test support): judge from the diff.";
        };
        return "\n\n## Catching test (assess it)\n\n" + onBase
                + (st.prIntent == null ? "" : "\n\nPR description:\n\n> " + st.prIntent.replace("\n", "\n> "))
                + "\n\nFollow `references/catching-assessment.md`: `expected-change` when the PR means this behaviour,"
                + " `product-defect` for a catch you would bet on (a human confirms it), `spec-gap` when the PR is"
                + " silent. Report only catches you would bet on.";
    }

    Map<String, Object> reviewNode(WorkState st, WorkState.ItemState s, PlanItem item, Spec spec, String kind) {
        // the verdict must come back with this token: it binds the verdict to this review round
        st.seq++;
        s.token = BriefWriter.token(st.session.id, st.seq);
        if (s.reviewBaseline == null) {
            s.reviewBaseline = new ChangeChecker(paths).capture(); // e.g. reopened by the session-end verify
        }
        String details;
        if (kind.equals("oracle-review")) {
            details = "The test passed. Check that it asserts exactly what the THEN clauses say, on the right object, "
                    + "and that inputs really exercise the WHEN. Test file: `"
                    + (item.feature != null
                            ? item.feature + "` (scenario @scenario:" + item.ref
                                    + "; its Then steps are the assertions, " + "asserted by `"
                                    + paths.testSourceRel(item.steps) + "`)"
                            : paths.testSourceRel(item.testClass) + "`")
                    + "."
                    + (s.structuralOracleChange
                            ? "\n\n**Locked assertions were restructured (values unchanged): confirm the meaning is the same.**"
                            : "")
                    + (s.inputsChangedAfterAssertion
                            ? "\n\n**Inputs/fixtures changed after an assertion failure: make sure they were not bent to make the test pass.**"
                            : "");
        } else {
            details = "The test failed with `" + (s.lastError == null ? "?" : s.lastError.code) + "`:\n\n```\n"
                    + (s.lastError == null || s.lastError.message == null ? "" : s.lastError.message) + "\n```\n\n"
                    + "Decide whether the test, the spec or the product is wrong. Never recommend changing the expected value to the actual value."
                    + (s.verdict != null && s.verdict.equals("flaky")
                            ? "\n\ngtaw re-ran it and got different results: likely `flaky`."
                            : "")
                    + ("catching".equals(item.intent) ? catchingDetails(st, s) : "");
        }
        Path brief = briefs.review(st.seq, s, item, spec, kind, details);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("itemId", item.id);
        extra.put("agent", "gta-reviewer");
        extra.put("kind", kind);
        extra.put("brief", paths.rel(brief));
        extra.put("token", s.token);
        return node("review", extra);
    }

    private String buildLog(RunResult run) {
        try {
            return run.logFile == null ? "" : Files.readString(paths.root().resolve(run.logFile));
        } catch (java.io.IOException e) {
            return "";
        }
    }

    public Map<String, Object> check(String itemId, String token) {
        try (WorkLock ignored = WorkLock.acquire(paths.lock())) {
            WorkState st = store.load();
            WorkState.ItemState s = requireToken(st, itemId, token, ItemStatus.AUTHORING, ItemStatus.REPAIRING);
            if (s.checks >= config.budgets.maxChecksPerItem) {
                throw new GtaException(
                        ErrorCode.STATE_BUDGET_EXHAUSTED,
                        "Check budget used (" + s.checks + ")",
                        "Submit with ./gtaw submit --item " + itemId + " --token " + token);
            }
            s.checks++;
            PlanItem item = store.planItem(itemId);
            Map<String, Object> out = new LinkedHashMap<>();
            // the change check runs on every check too (plan §5.8): the test runs on the tree submit will see
            ChangeChecker.Result scope = new ChangeChecker(paths)
                    .check(
                            s.baseline,
                            item.ownsFiles,
                            paths.recover().resolve(Ids.itemKey(item.id) + "-check-" + st.seq + "-" + s.checks),
                            true);
            if (!scope.ok()) {
                out.put("outOfScopeReverted", scope.restored());
                if (!scope.unrestorable().isEmpty()) {
                    out.put("outOfScopeNotRestorable", scope.unrestorable());
                }
            }
            String runId = Ids.newRunId(git.head());
            RunResult run = ctx.runs.runItem(runId, item, false, false);
            AssertionScanner.ScenarioOracle oracle = ctx.runs.scanOracle(item);
            out.put("runId", runId);
            out.put("checksLeft", config.budgets.maxChecksPerItem - s.checks);
            out.putAll(TestRuns.summarize(run));
            if (!item.isFoundation() && !item.oracle.reviewerChecked && oracle.found()) {
                out.put(
                        "missingExpectedValues",
                        AssertionScanner.missingThenLiterals(item.oracle.then, oracle.tokens()));
            }
            if (s.lock == null && TestRuns.reached(run) && !item.isFoundation()) {
                s.lock = OracleLock.create(oracle, item.oracle.then, runId);
                out.put("oracleLocked", s.lock.tokens);
            } else if (s.lock != null) {
                OracleLock.Check c = OracleLock.check(s.lock, oracle);
                out.put("oracleLock", c.verdict().name().toLowerCase(Locale.ROOT));
                if (!c.missingTokens().isEmpty()) {
                    out.put("lockedValuesMissing", c.missingTokens());
                }
            }
            store.save(st);
            return out;
        }
    }

    public Map<String, Object> submitItem(String itemId, String token) {
        try (WorkLock ignored = WorkLock.acquire(paths.lock())) {
            WorkState st = store.load();
            WorkState.ItemState s = requireToken(st, itemId, token, ItemStatus.AUTHORING, ItemStatus.REPAIRING);
            Map<String, Object> out = submitInternal(st, store.planItem(itemId), s, false);
            store.save(st);
            return out;
        }
    }

    /**
     * {@code gtaw submit --question} (plan §5.10): the test author asks a person instead of guessing. The brief's token
     * is spent, the question waits as an answer node, and the answer goes into the author's next brief.
     */
    public Map<String, Object> submitQuestion(String itemId, String token, String question, String recommended) {
        if (question == null || question.isBlank()) {
            throw new GtaException(
                    ErrorCode.USAGE_INVALID_ARGUMENT,
                    "--question is empty",
                    "Ask one concrete question: ./gtaw submit --item " + itemId
                            + " --token <t> --question '<q>' --recommend '<your best guess>'");
        }
        try (WorkLock ignored = WorkLock.acquire(paths.lock())) {
            WorkState st = store.load();
            WorkState.ItemState s = requireToken(st, itemId, token, ItemStatus.AUTHORING, ItemStatus.REPAIRING);
            if (s.questions.size() >= BriefWriter.QUESTIONS_PER_ITEM) {
                throw new GtaException(
                        ErrorCode.STATE_BUDGET_EXHAUSTED,
                        itemId + " already asked " + s.questions.size() + " questions",
                        "Decide from the spec and the answers in your brief; if the spec cannot be tested as written,"
                                + " submit the test and let it fail so the reviewer sees it");
            }
            PlanItem item = store.planItem(itemId);
            WorkState.AuthorQuestion q = new WorkState.AuthorQuestion();
            q.question = question.strip();
            q.recommended = recommended == null || recommended.isBlank() ? null : recommended.strip();
            s.questions.add(q);
            s.token = null; // the brief that asked is spent; the answer comes with a new one
            st.pending = ctx.prompts.authorQuestion(item, q.question, q.recommended);
            st.event(false, "ev.question", item.label());
            store.save(st);
            return NodeResults.answerNode(st.pending);
        }
    }

    /**
     * The author's question that a switch of flow or mode dropped before the person answered it (the switch may also
     * have reset the item to pending): ask it again before any new brief, or the author never gets the answer.
     */
    private Dispatch askOpenQuestion(WorkState st, WorkState.ItemState s, PlanItem item) {
        WorkState.AuthorQuestion asked = s.questions.isEmpty() ? null : s.questions.get(s.questions.size() - 1);
        if (asked == null || asked.answer != null) {
            return null;
        }
        st.pending = ctx.prompts.authorQuestion(item, asked.question, asked.recommended);
        return Dispatch.of(answerNode(st.pending));
    }

    /** The person's reply to a test author's question: a plain OK takes the recommendation, anything else is the answer. */
    Map<String, Object> answerQuestion(WorkState st, WorkState.Pending p, String text) {
        WorkState.ItemState s = st.item(p.itemId);
        WorkState.AuthorQuestion q = s.questions.isEmpty() ? null : s.questions.get(s.questions.size() - 1);
        String reply = text == null ? "" : text.strip();
        if (q == null || reply.isEmpty()) {
            throw new GtaException(
                    ErrorCode.USAGE_UNPARSEABLE_ANSWER,
                    "Empty answer",
                    p.recommended == null
                            ? "Reply with your answer"
                            : "Reply OK to take the recommendation, or with your own answer");
        }
        boolean ok = AnswerParser.isPlainOk(reply);
        if (ok && p.recommended == null) {
            throw new GtaException(
                    ErrorCode.USAGE_UNPARSEABLE_ANSWER, "There is no recommendation to take", "Reply with your answer");
        }
        q.answer = ok ? p.recommended : reply;
        st.pending = null;
        PlanItem item = store.planItem(p.itemId);
        st.event(false, "ev.question.answered", item.label());
        return result("answer recorded for " + p.itemId + "; run ./gtaw next for the author's new brief", null);
    }

    Map<String, Object> submitInternal(WorkState st, PlanItem item, WorkState.ItemState s, boolean rebuilt) {
        ItemStatus from = s.status;
        if (!rebuilt) {
            ChangeChecker.Result scope = new ChangeChecker(paths)
                    .check(
                            s.baseline,
                            item.ownsFiles,
                            paths.recover().resolve(Ids.itemKey(item.id) + "-" + st.seq),
                            true);
            for (String changed : scope.changed()) {
                if (!scope.outOfScope().contains(changed) && !s.written.contains(changed)) {
                    s.written.add(changed);
                }
            }
            st.move(s, ItemStatus.VERIFYING);
            if (!scope.ok()) {
                if (!scope.foreignCommits().isEmpty()) {
                    // history is never rewritten by gtaw: a human must look at the commits
                    s.lastError = lastError(
                            s,
                            ErrorCode.POLICY_OUT_OF_SCOPE_CHANGE,
                            "commits not made by gtaw: " + scope.foreignCommits());
                    return needsHuman(
                            st,
                            item,
                            s,
                            "commits made outside gtaw since the brief (" + String.join(", ", scope.foreignCommits())
                                    + ") touch " + scope.unrestorable()
                                    + ". Agents must not run git; revert or keep them yourself, then answer A to retry");
                }
                return fail(
                        st,
                        item,
                        s,
                        ErrorCode.POLICY_OUT_OF_SCOPE_CHANGE,
                        "Changed files outside ownsFiles were reverted: " + scope.restored()
                                + (scope.unrestorable().isEmpty()
                                        ? ""
                                        : "; not restorable (pre-existing changes): " + scope.unrestorable()));
            }
        }
        // tags come from the spec and the plan, never from the author (plan §9.5)
        if (item.feature != null) {
            RuleRepair.normalizeFeatureTags(paths.root().resolve(item.feature), item);
        } else {
            RuleRepair.normalizeTags(paths.testSource(item.testClass), item);
        }
        String runId = Ids.newRunId(git.head());
        RunResult run = ctx.runs.runItem(runId, item, false, false);
        s.evidenceRunId = runId;
        if (!run.timedOut && (run.compileError || run.cases.isEmpty())) {
            // rules before the LLM: fix deterministic slips in the item's own test, then run again once
            List<String> repaired = item.feature != null
                    ? RuleRepair.apply(paths.testSource(item.steps), item, run.compileError ? buildLog(run) : "", false)
                    : RuleRepair.apply(
                            paths.testSource(item.testClass),
                            item,
                            run.compileError ? buildLog(run) : "",
                            run.cases.isEmpty());
            if (!repaired.isEmpty()) {
                repaired.forEach(r -> com.gta.core.state.Lessons.record(
                        paths, "rule-repair", item.capability + " " + item.layer + " test", r));
                runId = Ids.newRunId(git.head());
                run = ctx.runs.runItem(runId, item, false, false);
                s.evidenceRunId = runId;
            }
        }
        if (run.timedOut) {
            // counted like any other failure, so a hanging test reaches a human instead of being resubmitted forever
            return fail(
                    st,
                    item,
                    s,
                    ErrorCode.TEST_TIMEOUT,
                    "The test run exceeded budgets.nodeTimeoutMinutes (" + config.budgets.nodeTimeoutMinutes
                            + " min); look for missing timeouts (Awaitility, embedded brokers) — see " + run.logFile);
        }
        if (run.compileError) {
            return fail(st, item, s, ErrorCode.BUILD_COMPILE_ERROR, run.compileMessage);
        }
        if (run.cases.isEmpty()) {
            return fail(
                    st,
                    item,
                    s,
                    ErrorCode.TEST_NOT_FOUND,
                    item.feature != null
                            ? "No scenario tagged @scenario:" + item.ref + " ran: write it in " + item.feature
                                    + " (the Cucumber suite " + item.testClass + " runs the features)"
                            : "No test ran for " + item.testClass
                                    + (item.isFoundation() ? "" : " with @Tag(\"scenario:" + item.ref + "\")"));
        }
        AssertionScanner.ScenarioOracle oracle = ctx.runs.scanOracle(item);
        if (!item.isFoundation()) {
            if (s.lock == null && TestRuns.reached(run)) {
                s.lock = OracleLock.create(oracle, item.oracle.then, runId);
            }
            if (!item.oracle.reviewerChecked) {
                List<String> missing = AssertionScanner.missingThenLiterals(item.oracle.then, oracle.tokens());
                if (!missing.isEmpty()) {
                    return fail(
                            st,
                            item,
                            s,
                            ErrorCode.POLICY_ORACLE_MISMATCH,
                            "Expected values from the spec are not asserted: " + missing);
                }
            }
            OracleLock.Check lockCheck = OracleLock.check(s.lock, oracle);
            if (lockCheck.verdict() == OracleLock.Verdict.MODIFIED) {
                return fail(
                        st,
                        item,
                        s,
                        ErrorCode.POLICY_ORACLE_MODIFIED,
                        "Locked expected values were changed or removed: " + lockCheck.missingTokens()
                                + ". Restore them; only a human can relock.");
            }
            // scenarios of a flow and layer share a test class: submit re-checks the locks of its passed and pinned
            // items
            for (PlanItem other : store.loadPlan()) {
                WorkState.ItemState os = st.items.get(other.id);
                if (other.id.equals(item.id)
                        || os == null
                        || (os.status != ItemStatus.PASSED && os.status != ItemStatus.DEFECT_FOUND)
                        || !Objects.equals(other.testClass, item.testClass)
                        || !Objects.equals(other.feature, item.feature)) {
                    continue;
                }
                OracleLock.Check otherCheck = OracleLock.check(os.lock, ctx.runs.scanOracle(other));
                if (otherCheck.verdict() == OracleLock.Verdict.MODIFIED) {
                    return fail(
                            st,
                            item,
                            s,
                            ErrorCode.POLICY_ORACLE_MODIFIED,
                            "Locked expected values of " + other.ref + " (passed) were changed or removed: "
                                    + otherCheck.missingTokens() + ". Restore them; only a human can relock.");
                }
            }
            OracleLock.extend(s.lock, oracle, item.oracle.then);
            s.structuralOracleChange = lockCheck.verdict() == OracleLock.Verdict.STRUCTURAL_CHANGE;
            if (s.lock != null
                    && s.lastError != null
                    && ErrorCode.find(s.lastError.code)
                            .map(ErrorCode::needsTriage)
                            .orElse(false)
                    && !Objects.equals(s.lock.watched, oracle.watchedHash())) {
                s.inputsChangedAfterAssertion = true;
            }
        }
        List<TestOutcome> failures = run.failures();
        if ("known-defect".equals(s.intentOverride)
                && !run.cases.isEmpty()
                && run.cases.stream().allMatch(c -> "known-defect".equals(c.outcome))) {
            if (item.feature != null && !hasCucumberPinHook()) {
                // without the hook a plain build runs the pinned scenario and goes red (gta-junit KnownDefects)
                return fail(
                        st,
                        item,
                        s,
                        ErrorCode.TEST_CODE_ERROR,
                        "Pinned Cucumber scenarios need the hook that keeps a plain build green: add a @Before(order = 0)"
                                + " hook calling KnownDefects.abortPinnedOutsideGta(scenario.getSourceTagNames()) to the"
                                + " glue (see the brief)");
            }
            // the pin must hold the failure the person confirmed, not any failure (an empty failure= pins any)
            String confirmed = s.lastError == null ? null : s.lastError.defectFingerprint;
            List<String> otherFailure = run.cases.stream()
                    .filter(c -> confirmed != null
                            && (c.message == null || !c.message.contains("still failing as recorded: " + confirmed)))
                    .map(c -> c.method + ": " + c.message)
                    .toList();
            if (!otherFailure.isEmpty()) {
                return fail(
                        st,
                        item,
                        s,
                        ErrorCode.POLICY_UNCONFIRMED_KNOWN_DEFECT,
                        "The pin does not hold the confirmed failure " + confirmed + ": " + otherFailure
                                + ". Write @KnownDefect(failure = \"" + confirmed + "\") and keep the test failing"
                                + " for the confirmed reason");
            }
            st.move(s, ItemStatus.DEFECT_FOUND);
            ctx.committer.commitItem(st, item, s, runId, "pin known defect " + item.ref);
            ctx.escalations.writeEscalation(
                    item,
                    s,
                    "Confirmed product defect, pinned with @KnownDefect (fingerprint "
                            + (s.lastError == null ? "-" : s.lastError.defectFingerprint) + ").");
            // not counted against the session budget: the item was already counted when it reached the human
            st.event(false, "ev.defect.pinned", item.ref);
            return result(
                    "defect-found: " + item.id + " pinned with @KnownDefect (build stays green)",
                    Map.of("runId", runId));
        }
        boolean anyPinned = run.cases.stream().anyMatch(c -> "known-defect".equals(c.outcome));
        if (anyPinned && !"known-defect".equals(s.intentOverride)) {
            // @KnownDefect turns a failure green, so only a human's confirmation may introduce it
            boolean pinnedOnly = run.cases.stream().allMatch(c -> "known-defect".equals(c.outcome));
            if (rebuilt && pinnedOnly && ctx.committer.confirmedPin(item)) {
                st.move(s, ItemStatus.DEFECT_FOUND);
                return result(
                        "defect-found: " + item.id + " (adopted; the pin was confirmed earlier)",
                        Map.of("runId", runId));
            }
            return fail(
                    st,
                    item,
                    s,
                    ErrorCode.POLICY_UNCONFIRMED_KNOWN_DEFECT,
                    "@KnownDefect may only be added after a human confirmed the defect; remove it and let the failure be triaged");
        }
        List<String> skipped = run.cases.stream()
                .filter(c -> "skipped".equals(c.outcome))
                .map(c -> c.method)
                .toList();
        if (failures.isEmpty() && !skipped.isEmpty()) {
            // a skipped test verifies nothing: @Disabled or a failed assumption must not read as a pass; a real
            // failure in the same run still goes to triage
            return fail(
                    st,
                    item,
                    s,
                    ErrorCode.POLICY_TEST_SKIPPED,
                    "Skipped, so nothing was verified: " + skipped
                            + ". Remove @Disabled and assumptions that skip the test; if the environment skips it (a"
                            + " missing variable or tool), the test cannot verify anything here: test without it");
        }
        if (failures.isEmpty()) {
            if ("reproducing".equals(item.intent)) {
                return fail(
                        st,
                        item,
                        s,
                        ErrorCode.TEST_ASSERTION_FAILED,
                        "A reproducing test must fail for the reported reason, but it passed");
            }
            if (config.qualityGates.oracleReview && !item.isFoundation()) {
                s.reviewBaseline = new ChangeChecker(paths).capture(); // the tree that ran is the one reviewed
                s.token = null; // the author's token is spent: the verdict needs the reviewer's own (plan §4.2)
                st.move(s, ItemStatus.REVIEWING);
                return result(
                        "passed run " + runId + "; waiting for the reviewer's oracle review", Map.of("runId", runId));
            }
            return markPassed(st, item, s, runId);
        }
        TestOutcome first = failures.get(0);
        // a code this version does not know is treated as unclassified: triage is the safe default
        ErrorCode code = ErrorCode.find(first.code).orElse(ErrorCode.TEST_SUT_ERROR);
        String message = (first.failureType == null ? "" : first.failureType + ": ")
                + (first.message == null ? "" : first.message);
        if (code.isMechanical()) {
            return fail(st, item, s, code, message + "\n" + firstLines(first.stack, 8));
        }
        // assertion / SUT error / timeout: re-run twice before triage (plan §5.3)
        int consistent = 0;
        for (int i = 0; i < 2; i++) {
            RunResult again = ctx.runs.runItem(Ids.newRunId(git.head()), item, false, false);
            if (again.timedOut || !again.failures().isEmpty()) {
                consistent++;
            }
        }
        s.lastError = lastError(s, code, message);
        if (!"known-defect".equals(s.intentOverride)) { // a pin attempt keeps the failure the person confirmed
            s.lastError.defectFingerprint = FailureClassifier.knownDefectFingerprint(first.failureType, first.message);
        }
        s.verdict = consistent < 2 ? "flaky" : null;
        if ("catching".equals(item.intent) && consistent == 2) {
            // rule before the assessor (plan §6): did the change make it fail? the base run decides
            s.onBase = ctx.runs.onBase(st.prBase, item, requirementRefs(item));
        }
        // a pin attempt of the confirmed defect that still fails goes to triage: the person already answered
        if ("reproducing".equals(item.intent)
                && !"known-defect".equals(s.intentOverride)
                && consistent == 2
                && code == ErrorCode.TEST_ASSERTION_FAILED) {
            s.reason = "defect: reproducing test fails for the reported reason";
            Map<String, Object> out = needsHuman(st, item, s, s.reason);
            st.consecutiveFailures = 0; // the reported defect is confirmed: a finding, not an authoring failure
            return out;
        }
        st.event(false, "ev.test.failed", item.ref, oneLine(message));
        st.event(true, consistent == 2 ? "chk.reruns" : "chk.flaky", item.ref);
        s.reviewBaseline = new ChangeChecker(paths).capture(); // the tree that ran is the one triaged
        s.token = null; // the author's token is spent: the triage needs the reviewer's own (plan §4.2)
        st.move(s, ItemStatus.TRIAGING);
        return result(
                code.name() + " (" + (consistent == 2 ? "reproducible" : "flaky: " + consistent + "/2 re-runs failed")
                        + "); waiting for the reviewer's triage",
                Map.of("runId", runId, "code", code.name()));
    }

    public Map<String, Object> submitReview(String itemId, String token, String verdict, String reason) {
        try (WorkLock ignored = WorkLock.acquire(paths.lock())) {
            WorkState st = store.load();
            WorkState.ItemState s = requireToken(st, itemId, token, ItemStatus.REVIEWING, ItemStatus.TRIAGING);
            PlanItem item = store.planItem(itemId);
            if (s.reviewBaseline == null) {
                // a round issued before gtaw recorded the reviewed tree: never judge it unchecked, issue it again
                s.token = null;
                store.save(st);
                throw new GtaException(
                        ErrorCode.STATE_STALE_SESSION,
                        "This review round of " + itemId + " was issued without a record of the reviewed files",
                        "Run ./gtaw next to get a new review round and token");
            }
            Map<String, Object> out = reviewerChanges(st, item, s);
            if (out != null) {
                s.token = null;
                s.reviewBaseline = null;
                store.save(st);
                return out;
            }
            if (s.status == ItemStatus.REVIEWING) {
                if ("accept".equals(verdict)) {
                    st.event(true, "chk.reviewer", item.ref);
                    out = markPassed(st, item, s, s.evidenceRunId);
                } else if ("reject".equals(verdict)) {
                    com.gta.core.state.Lessons.record(
                            paths, "reviewer", item.capability + " " + item.layer + " test", reason);
                    out = fail(st, item, s, ErrorCode.TEST_CODE_ERROR, "Reviewer rejected the oracle: " + reason);
                } else {
                    throw new GtaException(
                            ErrorCode.USAGE_INVALID_ARGUMENT,
                            "Oracle review verdict must be accept or reject",
                            "Use --verdict accept|reject");
                }
            } else if (s.status == ItemStatus.TRIAGING) {
                if (!Triage.VERDICTS.contains(verdict)) {
                    throw new GtaException(
                            ErrorCode.USAGE_INVALID_ARGUMENT,
                            "Unknown triage verdict " + verdict,
                            "Use one of " + Triage.VERDICTS);
                }
                out = ctx.triage.applyTriage(st, item, s, verdict, reason);
            } else {
                throw new GtaException(
                        ErrorCode.STATE_ILLEGAL_TRANSITION,
                        itemId + " is " + s.status.id() + ", not under review",
                        "Run ./gtaw next");
            }
            s.token = null; // one verdict per review round
            s.reviewBaseline = null;
            store.save(st);
            return out;
        }
    }

    /**
     * The change check of a review round (plan §5.8): nothing may change between the run that is reviewed and the
     * verdict, neither by the reviewer nor by the author, so an accept commits exactly the test that ran. Changes are
     * reverted where they can be and the verdict is not used: the author's next submit runs and checks the test again.
     */
    private Map<String, Object> reviewerChanges(WorkState st, PlanItem item, WorkState.ItemState s) {
        ChangeChecker.Result scope = new ChangeChecker(paths)
                .check(
                        s.reviewBaseline,
                        List.of(),
                        paths.recover().resolve(Ids.itemKey(item.id) + "-review-" + st.seq),
                        true);
        if (scope.ok()) {
            return null;
        }
        if (!scope.foreignCommits().isEmpty()) {
            s.lastError =
                    lastError(s, ErrorCode.POLICY_OUT_OF_SCOPE_CHANGE, "the reviewer changed " + scope.outOfScope());
            return needsHuman(
                    st,
                    item,
                    s,
                    "commits made outside gtaw during the review (" + String.join(", ", scope.foreignCommits())
                            + "). Agents must not run git; revert or keep them yourself, then answer A to retry");
        }
        return fail(
                st,
                item,
                s,
                ErrorCode.POLICY_OUT_OF_SCOPE_CHANGE,
                "A review may change nothing; the reviewer changed " + scope.outOfScope() + " (reverted: "
                        + scope.restored() + ")");
    }

    Map<String, Object> fail(WorkState st, PlanItem item, WorkState.ItemState s, ErrorCode code, String message) {
        s.lastError = lastError(s, code, message);
        s.attempts++;
        if (s.lastError.repeats >= 2) {
            return needsHuman(st, item, s, "the same failure happened twice in a row: " + code.name());
        }
        if (s.attempts >= config.budgets.maxAttemptsPerItem) {
            return needsHuman(st, item, s, "repair attempts exhausted (" + s.attempts + "): " + code.name());
        }
        st.move(s, ItemStatus.REPAIRING);
        st.event(false, "ev.test.repair", item.label(), code.name());
        Map<String, Object> more = new LinkedHashMap<>();
        more.put("code", code.name());
        more.put("attemptsLeft", config.budgets.maxAttemptsPerItem - s.attempts);
        more.put("detail", firstLines(message, 12));
        return result(code.name() + ": fix it, check, then submit again", more);
    }

    static WorkState.LastError lastError(WorkState.ItemState s, ErrorCode code, String message) {
        WorkState.LastError e = new WorkState.LastError();
        e.code = code.name();
        e.message = message;
        e.fingerprint = FailureClassifier.fingerprint(code.name(), message);
        e.repeats = s.lastError != null && e.fingerprint.equals(s.lastError.fingerprint) ? s.lastError.repeats + 1 : 1;
        // the confirmed defect's failure: a failed pin attempt must not lose what @KnownDefect(failure) names
        e.defectFingerprint = s.lastError == null ? null : s.lastError.defectFingerprint;
        return e;
    }

    Map<String, Object> needsHuman(WorkState st, PlanItem item, WorkState.ItemState s, String reason) {
        return needsHuman(st, item, s, reason, false);
    }

    /**
     * @param defect a suspected product defect: the reviewer's reason is already in the status block, so the event
     *     asks the question instead of repeating it
     */
    Map<String, Object> needsHuman(WorkState st, PlanItem item, WorkState.ItemState s, String reason, boolean defect) {
        s.reason = reason;
        if (s.status != ItemStatus.NEEDS_HUMAN) {
            st.move(s, ItemStatus.NEEDS_HUMAN);
        }
        st.consecutiveFailures++;
        st.itemsThisSession++;
        if (defect) {
            st.event(false, "ev.needs.defect", item.label());
        } else {
            st.event(false, "ev.needs.human", item.label(), firstLines(reason, 1));
        }
        ctx.escalations.writeEscalation(item, s, reason);
        return result("needs-human: " + item.id + " — " + reason, null);
    }

    Map<String, Object> markPassed(WorkState st, PlanItem item, WorkState.ItemState s, String runId) {
        st.move(s, ItemStatus.PASSED);
        if ("known-defect".equals(s.intentOverride)) {
            s.intentOverride = null;
        }
        ctx.committer.commitItem(st, item, s, runId, item.title);
        st.sessionPassed.add(item.id);
        st.itemsThisSession++;
        st.consecutiveFailures = 0;
        st.event(false, "ev.test.passed", item.label());
        return result(
                "passed: " + item.id + " (run " + runId + ", commit "
                        + (s.commit == null ? "-" : s.commit.substring(0, 7)) + ")",
                null);
    }

    WorkState.ItemState requireToken(WorkState st, String itemId, String token, ItemStatus... allowed) {
        WorkState.ItemState s = st.item(itemId);
        if (s.token == null || !s.token.equals(token)) {
            throw new GtaException(
                    ErrorCode.STATE_STALE_SESSION,
                    "Token does not match the current brief of " + itemId,
                    "Run ./gtaw next to get the current brief and token");
        }
        if (List.of(allowed).stream().noneMatch(a -> a == s.status)) {
            throw new GtaException(
                    ErrorCode.STATE_ILLEGAL_TRANSITION, itemId + " is " + s.status.id(), "Run ./gtaw next");
        }
        return s;
    }

    /** True when a test source calls gta-junit's KnownDefects hook (a Cucumber service's glue). */
    private boolean hasCucumberPinHook() {
        if (!Files.isDirectory(paths.testJava())) {
            return false;
        }
        try (java.util.stream.Stream<Path> files = Files.walk(paths.testJava())) {
            return files.filter(f -> f.toString().endsWith(".java")).anyMatch(f -> {
                try {
                    return Files.readString(f).contains("KnownDefects.abortPinnedOutsideGta");
                } catch (java.io.IOException e) {
                    return false;
                }
            });
        } catch (java.io.IOException e) {
            return false;
        }
    }
}
