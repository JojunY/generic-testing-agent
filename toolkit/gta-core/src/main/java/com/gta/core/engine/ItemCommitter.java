package com.gta.core.engine;

import com.gta.core.change.Baseline;
import com.gta.core.change.ChangeChecker;
import com.gta.core.config.GtaPaths;
import com.gta.core.error.GtaException;
import com.gta.core.oracle.OracleLock;
import com.gta.core.oracle.OracleShard;
import com.gta.core.plan.PlanItem;
import com.gta.core.state.ItemStatus;
import com.gta.core.state.WorkState;
import com.gta.core.util.AtomicFiles;
import com.gta.core.util.Git;
import com.gta.core.util.Ids;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Commits a finished item together with its oracle lock, through the commit ledger (plan §5.4). */
final class ItemCommitter {
    private final EngineContext ctx;
    private final GtaPaths paths;
    private final Git git;

    ItemCommitter(EngineContext ctx) {
        this.ctx = ctx;
        this.paths = ctx.paths;
        this.git = ctx.git;
    }

    private boolean isTestCode(String rel) {
        return rel.startsWith(paths.inModule(GtaPaths.TEST_JAVA + "/"))
                || rel.startsWith(paths.inModule(GtaPaths.TEST_RESOURCES + "/"));
    }

    void commitItem(WorkState st, PlanItem item, WorkState.ItemState s, String runId, String summary) {
        Baseline baseline = s.baseline == null ? new ChangeChecker(paths).capture() : s.baseline;
        List<String> files = new ArrayList<>();
        List<String> mixed = new ArrayList<>();
        List<String> changedSince = new ChangeChecker(paths).changedSince(baseline);
        for (String changed : changedSince) {
            if (!ChangeChecker.matchesAny(changed, item.ownsFiles)) {
                continue;
            }
            boolean testCode = isTestCode(changed);
            if (baseline.dirty.containsKey(changed) && (!testCode || s.sharesDeveloperFile)) {
                // e.g. pom.xml with the developer's own uncommitted edits: never commit those on their behalf.
                // Test classes are shared by the items of a flow, so earlier items' uncommitted work is gta's own,
                // unless the class is the developer's (a naming conflict answered "add gta's tests to it").
                mixed.add(changed);
            } else {
                files.add(changed);
            }
        }
        // the item's own test, written in an earlier attempt and unchanged since the latest baseline (a retry)
        for (String own : s.written) {
            if (!changedSince.contains(own)
                    && baseline.dirty.containsKey(own)
                    && ChangeChecker.matchesAny(own, item.ownsFiles)) {
                // the retry's baseline cannot tell gta's edit of a pom.xml from the developer's: they commit it
                (isTestCode(own) && !s.sharesDeveloperFile ? files : mixed).add(own);
            }
        }
        if (!mixed.isEmpty()) {
            s.reason = "not committed because they also contain your uncommitted edits: " + mixed
                    + " — commit them yourself";
        }
        Path shardPath = paths.oracleShard(item.flowId);
        // gtaw's own writes that go into this commit, undone when the commit fails
        Map<Path, String> before = new LinkedHashMap<>();
        for (Path p : List.of(shardPath, paths.cases(item.flowId), paths.casesIndex())) {
            before.put(p, readIfExists(p));
        }
        if (!item.isFoundation() && s.lock != null) {
            Map<String, OracleShard.Entry> shard = OracleShard.read(shardPath);
            OracleShard.Entry e = new OracleShard.Entry();
            e.scenarioRevision = item.scenarioRevision;
            e.fingerprint = OracleLock.fingerprint(
                    OracleLock.lockedStatements(ctx.runs.scanOracle(item).assertionStatements(), s.lock.tokens));
            e.tokens = s.lock.tokens;
            e.testClass = item.testClass;
            e.intent = item.intent;
            e.source = item.oracle.source;
            OracleShard.Entry old = shard.get(item.id);
            if (old != null && old.relockedBy != null && e.fingerprint.equals(old.fingerprint)) {
                // the same locked assertions: the human's relock record stays, so the gate still sees who relocked
                e.relockedBy = old.relockedBy;
                e.reason = old.reason;
                e.relockedAt = old.relockedAt;
            }
            shard.put(item.id, e);
            OracleShard.write(shardPath, shard);
            files.add(paths.rel(shardPath));
        }
        if (files.isEmpty()) {
            return;
        }
        if (!item.isFoundation()) {
            files.addAll(ctx.cases.afterItemCommit(item, runId, s.status == ItemStatus.DEFECT_FOUND));
        }
        String msg = "test(" + item.domain() + "): " + summary + "\n\nGta-Item: " + item.id + "\nGta-Run: " + runId;
        try {
            ctx.commit(files, msg).ifPresent(sha -> s.commit = sha);
            s.written.clear();
        } catch (GtaException e) {
            // keep the shard and the commit together: the next submit must not see gtaw's own write as an agent change
            before.forEach(ItemCommitter::restore);
            throw e;
        }
    }

    static String readIfExists(Path file) {
        try {
            return Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void restore(Path file, String content) {
        try {
            if (content == null) {
                Files.deleteIfExists(file);
            } else {
                AtomicFiles.write(file, content);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A pin is confirmed when gtaw committed the item's known-defect record (see EscalationWriter); the working tree does not count. */
    boolean confirmedPin(PlanItem item) {
        String rel = paths.rel(paths.escalations().resolve(Ids.itemKey(item.id) + ".md"));
        return git.show("HEAD", rel)
                .map(text -> text.contains(EscalationWriter.DEFECT_FOUND_MARKER))
                .orElse(false);
    }
}
