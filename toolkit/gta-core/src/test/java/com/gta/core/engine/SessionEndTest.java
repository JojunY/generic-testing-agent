package com.gta.core.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.gta.core.change.ChangeChecker;
import com.gta.core.config.GtaPaths;
import com.gta.core.gate.Gate;
import com.gta.core.oracle.Lock;
import com.gta.core.oracle.OracleShard;
import com.gta.core.plan.PlanItem;
import com.gta.core.run.RunResult;
import com.gta.core.run.TestOutcome;
import com.gta.core.run.TestRunnerFake;
import com.gta.core.state.ItemStatus;
import com.gta.core.state.StateStore;
import com.gta.core.state.WorkState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Session end (plan §8): the gate against the base branch and the reports. */
class SessionEndTest {
    @TempDir
    Path root;

    GtaPaths paths;

    @BeforeEach
    void service() {
        paths = OrderServiceTestData.create(root);
    }

    private SessionEnd sessionEnd() {
        return new EngineContext(root, new TestRunnerFake()).sessionEnd;
    }

    @Test
    void shouldCompareWithTheRemoteMainBranchFirst() {
        assertEquals("main", sessionEnd().defaultBase());

        OrderServiceTestData.git(root, "update-ref", "refs/remotes/origin/main", "HEAD");
        assertEquals("origin/main", sessionEnd().defaultBase());

        OrderServiceTestData.git(root, "update-ref", "-d", "refs/remotes/origin/main");
        OrderServiceTestData.git(root, "branch", "-m", "main", "trunk");
        assertEquals("HEAD", sessionEnd().defaultBase(), "no conventional base: the current commit");
    }

    @Test
    void shouldGateOnReportsFromCi() throws Exception {
        Path reports = Files.createDirectories(root.resolve("target/surefire-reports"));
        Files.writeString(
                reports.resolve("TEST-x.xml"), "<testsuite><testcase classname=\"x\" name=\"y()\"/></testsuite>");

        assertEquals("pass", sessionEnd().gate(null, List.of(reports)).decision, "nothing was locked on the base yet");
    }

    @Test
    void shouldGiveAnUnstableItemAFreshScopeBaseline() throws Exception {
        OrderServiceTestData.plan(paths, OrderServiceTestData.item());
        WorkState st = new WorkState();
        WorkState.ItemState s = new WorkState.ItemState();
        s.id = OrderServiceTestData.ITEM;
        s.status = ItemStatus.PASSED;
        s.baseline = new ChangeChecker(paths).capture();
        st.items.put(s.id, s);
        Files.writeString(root.resolve("README.md"), "the developer's commit after the item passed\n");
        OrderServiceTestData.git(root, "add", "-A");
        OrderServiceTestData.git(root, "commit", "-qm", "developer");
        RunResult failed = new RunResult();
        failed.timedOut = true;

        new EngineContext(root, new TestRunnerFake().then(failed)).sessionEnd.verifyInternal(st, List.of(s.id));

        assertEquals(ItemStatus.TRIAGING, s.status);
        assertEquals(
                new ChangeChecker(paths).capture().head,
                s.baseline.head,
                "its repair is checked from now: the developer's later commit is not out of scope");
    }

    @Test
    void shouldGiveAnUnstableItemAFreshBudget() {
        OrderServiceTestData.plan(paths, OrderServiceTestData.item());
        WorkState st = new WorkState();
        WorkState.ItemState s = new WorkState.ItemState();
        s.id = OrderServiceTestData.ITEM;
        s.status = ItemStatus.PASSED;
        s.attempts = 1; // it passed after one repair
        s.checks = 6;
        st.items.put(s.id, s);
        RunResult failed = new RunResult();
        failed.timedOut = true;

        new EngineContext(root, new TestRunnerFake().then(failed)).sessionEnd.verifyInternal(st, List.of(s.id));

        assertEquals(ItemStatus.TRIAGING, s.status);
        assertEquals(0, s.attempts, "a reopened item gets its repairs before it goes to a person");
        assertEquals(0, s.checks);
    }

    @Test
    void shouldSayHowManyLockedScenariosTheGateChecked() {
        Messages en = Messages.of("en");
        Messages zh = Messages.of("zh-CN");
        for (int checked : new int[] {0, 1, 3}) {
            WorkState st = new WorkState();
            Gate.Result gate = new Gate.Result();
            gate.decision = "pass";
            gate.checkedScenarios = checked;

            SessionEnd.recordGateCheck(st, gate);

            WorkState.Event e = st.events.get(0);
            assertTrue(e.check, "the gate is a check, not something that happened");
            String line = en.t(e.key, e.args.toArray());
            String chinese = zh.t(e.key, e.args.toArray());
            assertTrue(line.endsWith(": pass"), line);
            switch (checked) {
                case 0 -> {
                    assertTrue(line.contains("no locked scenario yet"), "it claims no check it did not make: " + line);
                    assertTrue(
                            line.contains("; its decision: pass"),
                            "the empty check is not the decision's cause: " + line);
                    assertTrue(chinese.contains("还没有可供质量门禁检查的锁定场景；门禁结论：pass"), chinese);
                }
                case 1 -> {
                    assertTrue(line.contains("checked 1 locked scenario against"), line);
                    assertTrue(chinese.contains("检查 1 个锁定的场景"), chinese);
                }
                default -> {
                    assertTrue(line.contains("checked 3 locked scenarios against"), line);
                    assertTrue(chinese.contains("检查 3 个锁定的场景"), chinese);
                }
            }
        }
    }

    @Test
    void shouldRenderTheReportAndThePrCommentReadOnly() {
        assertTrue(sessionEnd().report("md").startsWith("# gta report"));
        assertTrue(sessionEnd().report("pr-comment").startsWith("## gta — behaviour & test report"));
        assertTrue(!Files.exists(paths.state()), "reports never write working state");
    }

    private static TestOutcome outcome(String outcome) {
        TestOutcome c = new TestOutcome();
        c.outcome = outcome;
        c.tags.add("scenario:order.create/s01");
        return c;
    }

    private WorkState pinned() {
        PlanItem item = OrderServiceTestData.item();
        item.intent = "reproducing";
        OrderServiceTestData.plan(paths, item);
        WorkState st = new WorkState();
        WorkState.ItemState s = new WorkState.ItemState();
        s.id = OrderServiceTestData.ITEM;
        s.status = ItemStatus.DEFECT_FOUND;
        s.intentOverride = "known-defect";
        s.baseline = new ChangeChecker(paths).capture();
        s.lock = new Lock();
        s.lock.tokens.add("201");
        st.items.put(s.id, s);
        return st;
    }

    @Test
    void shouldPassAFixedDefectOnceItsPinIsRemoved() {
        WorkState st = pinned();

        sessionEnd().releaseFixedDefects(st, List.of(outcome("passed")));

        WorkState.ItemState s = st.items.get(OrderServiceTestData.ITEM);
        assertEquals(ItemStatus.PASSED, s.status, "plan §5.4: defect-found → passed");
        assertEquals("hardening", new StateStore(paths).planItem(OrderServiceTestData.ITEM).intent);
        assertEquals(
                "hardening", OracleShard.read(paths.oracleShard("order.create")).get(OrderServiceTestData.ITEM).intent);
    }

    @Test
    void shouldKeepADefectPinnedWhileItStillReproducesOrThePinFails() {
        WorkState st = pinned();

        sessionEnd().releaseFixedDefects(st, List.of(outcome("known-defect")));
        assertEquals(ItemStatus.DEFECT_FOUND, st.items.get(OrderServiceTestData.ITEM).status, "still reproduces");

        sessionEnd().releaseFixedDefects(st, List.of(outcome("failed")));
        assertEquals(
                ItemStatus.DEFECT_FOUND,
                st.items.get(OrderServiceTestData.ITEM).status,
                "fixed but still pinned: the person removes the pin first");
    }
}
