package com.gta.core.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.gta.core.profile.ServiceProfile;
import com.gta.core.state.ItemStatus;
import com.gta.core.state.WorkState;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Service mode: every flow, riskiest first, and decisions parked while other flows go on (plan §6). */
class ServiceModeTest {
    private static ServiceProfile.EntryPoint entry(String flowId, int risk) {
        ServiceProfile.EntryPoint e = new ServiceProfile.EntryPoint();
        e.flowId = flowId;
        e.risk = risk;
        return e;
    }

    private static WorkState.Pending pending(String flowId) {
        WorkState.Pending p = new WorkState.Pending();
        p.type = "answer";
        p.flowId = flowId;
        return p;
    }

    @Test
    void shouldQueueEveryFlowRiskiestFirst() {
        ServiceProfile profile = new ServiceProfile();
        profile.entrypoints.addAll(List.of(entry("order.get", 2), entry("order.create", 9), entry("order.cancel", 6)));
        WorkState st = new WorkState();
        st.parked.add(pending("old.flow"));

        ServiceMode.start(st, profile);

        assertEquals("order.create", st.activeFlow);
        assertEquals(List.of("order.cancel", "order.get"), st.queue);
        assertTrue(st.parked.isEmpty(), "a new service run starts without old decisions");
        WorkState none = new WorkState();
        ServiceMode.start(none, new ServiceProfile());
        assertNull(none.activeFlow, "no flows");
    }

    @Test
    void shouldParkADecisionOnlyInServiceModeWhileAnotherFlowCanGoOn() {
        WorkState st = new WorkState();
        st.mode = ServiceMode.MODE;
        st.activeFlow = "order.create";
        st.pending = pending("order.create");
        st.queue.add("order.cancel");

        assertTrue(ServiceMode.park(st));

        assertNull(st.pending);
        assertEquals("order.cancel", st.activeFlow);
        assertEquals(List.of("order.create"), ServiceMode.waitingFlows(st));
        st.pending = pending("order.cancel");
        assertFalse(ServiceMode.park(st), "the last flow asks now");
        st.queue.add("order.refund");
        st.pending.type = "question";
        assertFalse(ServiceMode.park(st), "an author waits for its answer: questions are asked at once");
        st.queue.clear();
        st.pending.type = "answer";
        st.mode = "flow";
        st.queue.add("order.get");
        assertFalse(ServiceMode.park(st), "flow mode never parks");
    }

    @Test
    void shouldParkASharedSeedDecisionForTheFlowThatAskedIt() {
        // the seed item was planned by order.create; order.cancel, active now, asks about it too
        WorkState st = new WorkState();
        st.mode = ServiceMode.MODE;
        st.activeFlow = "order.cancel";
        st.pending = pending("order.create");
        st.queue.add("order.get");

        assertTrue(ServiceMode.park(st));

        assertEquals(List.of("order.cancel"), ServiceMode.waitingFlows(st), "order.cancel resumes when it is settled");
    }

    @Test
    void shouldAskTheOldestParkedDecisionFirst() {
        WorkState st = new WorkState();
        st.mode = ServiceMode.MODE;
        st.parked.addAll(List.of(pending("order.create"), pending("order.cancel")));

        assertTrue(ServiceMode.unpark(st));

        assertEquals("order.create", st.pending.flowId);
        assertEquals("order.create", st.activeFlow);
        assertEquals(List.of("order.cancel"), ServiceMode.waitingFlows(st));
        st.mode = "pr";
        assertFalse(ServiceMode.unpark(st));
    }

    @Test
    void shouldDropAParkedDecisionAboutAnItemThePersonSettledAlready() {
        // a domain's seed item belongs to every flow of the domain: its decision is parked once per flow
        WorkState st = new WorkState();
        st.mode = ServiceMode.MODE;
        WorkState.ItemState seed = new WorkState.ItemState();
        seed.id = "order#foundation-01";
        seed.status = ItemStatus.PASSED;
        st.items.put(seed.id, seed);
        WorkState.Pending stale = pending("order.create");
        stale.type = "escalation";
        stale.itemId = seed.id;
        st.parked.add(stale);

        assertFalse(ServiceMode.unpark(st), "the person answered the other copy and the seed passed");
        assertTrue(st.parked.isEmpty());
        assertEquals(List.of("order.create"), st.queue, "its flow goes on with its other items");

        seed.status = ItemStatus.NEEDS_HUMAN;
        st.parked.add(stale);
        assertTrue(ServiceMode.unpark(st), "still waiting for the person");
        assertEquals(stale, st.pending);
    }

    @Test
    void shouldDropAParkedNamingConflictThePersonSettledAlready() {
        WorkState st = new WorkState();
        st.mode = ServiceMode.MODE;
        WorkState.ItemState seed = new WorkState.ItemState();
        seed.id = "order#foundation-01";
        seed.sharesDeveloperFile = true; // answered A through another flow's copy
        st.items.put(seed.id, seed);
        WorkState.Pending copy = pending("order.cancel");
        copy.type = "naming-conflict";
        copy.itemId = seed.id;
        st.parked.add(copy);

        assertFalse(ServiceMode.unpark(st), "the question is not asked twice");
        assertEquals(List.of("order.cancel"), st.queue);

        seed.sharesDeveloperFile = false;
        st.queue.clear();
        st.parked.add(copy);
        assertTrue(ServiceMode.unpark(st), "not answered yet");
    }
}
