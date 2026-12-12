package com.gta.core.engine;

import com.gta.core.change.ChangeChecker;
import com.gta.core.config.GtaConfig;
import com.gta.core.config.GtaPaths;
import com.gta.core.error.ErrorCode;
import com.gta.core.error.GtaException;
import com.gta.core.plan.PlanItem;
import com.gta.core.state.ItemStatus;
import com.gta.core.state.StateStore;
import com.gta.core.state.WorkState;
import com.gta.core.util.Ids;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Session ownership (plan §5.2): start, idle takeover and recovery of interrupted nodes. */
final class SessionManager {
    private final GtaPaths paths;
    private final GtaConfig config;
    private final StateStore store;

    SessionManager(EngineContext ctx) {
        this.paths = ctx.paths;
        this.config = ctx.config;
        this.store = ctx.store;
    }

    /**
     * Starts a session when there is none, when the previous one ended cleanly, on an explicit takeover, or when the
     * previous one went idle. Only items an agent was editing (AUTHORING, REPAIRING) are reset, and only when the previous
     * session was interrupted (takeover or idle): items waiting for triage or review keep their state, unless the files
     * changed since their review round, when their test runs again first. After a clean end the open items get a fresh
     * scope baseline.
     */
    Map<String, Object> touchSession(WorkState st, boolean takeover) {
        Map<String, Object> recovered = new LinkedHashMap<>();
        Instant now = Instant.now();
        boolean idle = st.session != null && !st.sessionEnded && idleSince(st.session.lastSeenAt, now);
        boolean interrupted = st.session != null && (takeover || idle);
        if (st.session == null || st.sessionEnded || interrupted) {
            if (interrupted) {
                for (WorkState.ItemState s : st.items.values()) {
                    if (s.status == ItemStatus.AUTHORING || s.status == ItemStatus.REPAIRING) {
                        resetEditing(st, s, now, recovered);
                    }
                }
            } else if (st.session != null) {
                // the previous session ended cleanly: every agent change was checked and committed, so what changed
                // since (the developer's commits, a pull) is not an agent's work and must not fail the next scope check
                ChangeChecker cc = new ChangeChecker(paths);
                for (WorkState.ItemState s : st.items.values()) {
                    if (!s.status.terminal() && s.baseline != null) {
                        s.baseline = cc.capture();
                    }
                }
            }
            // a review round judges the run of the tree it recorded: when that tree changed since (the developer's
            // edits or commits, a reviewer that stopped mid-round), the test runs again on today's tree first, and a
            // new round reviews that run; nothing is reverted
            ChangeChecker review = new ChangeChecker(paths);
            for (WorkState.ItemState s : st.items.values()) {
                if ((s.status == ItemStatus.REVIEWING || s.status == ItemStatus.TRIAGING) && s.reviewBaseline != null) {
                    boolean changed;
                    try {
                        ChangeChecker.Result since = review.check(s.reviewBaseline, List.of(), null, false);
                        changed = !since.changed().isEmpty()
                                || !since.foreignCommits().isEmpty();
                    } catch (GtaException e) {
                        if (e.code() != ErrorCode.ENV_GIT_FAILED) {
                            throw e;
                        }
                        changed = true; // history was rewritten since the round (a reset, a rebase)
                    }
                    if (changed) {
                        st.move(s, ItemStatus.PENDING);
                        st.move(s, ItemStatus.VERIFYING);
                        s.baseline = review.capture();
                        s.reviewBaseline = null;
                        if (s.lastError != null) {
                            s.lastError.repeats = 0; // a re-run without a repair is no repeat (plan §5.4)
                        }
                        recovered.put(s.id, "the files changed since its review round: its test runs again first");
                    }
                }
            }
            // a brief or review round of an earlier session is stale (plan §5.2): the next dispatch issues new tokens
            st.items.values().forEach(s -> s.token = null);
            st.specWork.values().forEach(w -> w.token = null);
            WorkState.Session session = new WorkState.Session();
            session.id = Ids.newSessionId();
            session.startedAt = now.toString();
            st.session = session;
            st.itemsThisSession = 0;
            st.sessionPassed = new ArrayList<>();
            st.sessionEnded = false;
            st.consecutiveFailures = interrupted ? st.consecutiveFailures : 0;
        }
        st.session.lastSeenAt = now.toString();
        return recovered;
    }

    /**
     * An item an agent was editing goes back to pending; the files it changed in its scope are backed up first. They stay
     * in the tree and count as the item's own work, so its commit takes them although its next baseline holds them.
     */
    private void resetEditing(WorkState st, WorkState.ItemState s, Instant now, Map<String, Object> recovered) {
        Path backup = paths.recover().resolve(Ids.itemKey(s.id) + "-" + now.getEpochSecond());
        try {
            PlanItem item = store.planItem(s.id);
            ChangeChecker cc = new ChangeChecker(paths);
            if (s.baseline != null) {
                cc.changedSince(s.baseline).stream()
                        .filter(f -> ChangeChecker.matchesAny(f, item.ownsFiles))
                        .forEach(f -> {
                            cc.backup(f, backup);
                            if (!s.written.contains(f)) {
                                s.written.add(f);
                            }
                        });
            }
        } catch (GtaException e) {
            if (e.code() != ErrorCode.USAGE_UNKNOWN_ITEM) {
                throw e; // a corrupt plan is reported, not read as "not in the plan any more"
            }
        } catch (UncheckedIOException backupFailed) {
            recovered.put(
                    s.id + " (backup)", "failed: " + backupFailed.getCause().getMessage());
        }
        st.move(s, ItemStatus.PENDING);
        recovered.put(s.id, "reset to pending; files backed up to " + paths.rel(backup));
    }

    /**
     * The person moves to another flow ({@code --target}, incident or service mode) while items are mid-work. Their
     * scope baselines would count what the other flow changes before they come back as their own and revert it, so
     * they are treated as interrupted: an item an agent was editing goes back to pending, and a review round runs its
     * test again first.
     */
    void leaveFlow(WorkState st, Map<String, Object> recovered) {
        Instant now = Instant.now();
        ChangeChecker cc = new ChangeChecker(paths);
        for (WorkState.ItemState s : st.items.values()) {
            if (s.status == ItemStatus.AUTHORING || s.status == ItemStatus.REPAIRING) {
                resetEditing(st, s, now, recovered);
            } else if ((s.status == ItemStatus.REVIEWING || s.status == ItemStatus.TRIAGING)
                    && s.reviewBaseline != null) {
                st.move(s, ItemStatus.PENDING);
                st.move(s, ItemStatus.VERIFYING);
                s.baseline = cc.capture();
                s.reviewBaseline = null;
                if (s.lastError != null) {
                    s.lastError.repeats = 0; // a re-run without a repair is no repeat (plan §5.4)
                }
                recovered.put(s.id, "left for another flow: its test runs again first");
            }
        }
    }

    /** An unreadable timestamp (e.g. a hand-edited state file) counts as idle, so the session can be taken over. */
    private boolean idleSince(String lastSeenAt, Instant now) {
        if (lastSeenAt == null) {
            return false;
        }
        try {
            return Duration.between(Instant.parse(lastSeenAt), now).toMinutes() >= config.budgets.sessionIdleMinutes;
        } catch (DateTimeParseException unreadable) {
            return true;
        }
    }
}
