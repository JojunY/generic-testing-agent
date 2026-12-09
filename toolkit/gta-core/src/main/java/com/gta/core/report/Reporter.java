package com.gta.core.report;

import com.gta.core.config.GtaPaths;
import com.gta.core.error.ErrorCode;
import com.gta.core.error.GtaException;
import com.gta.core.gate.Gate;
import com.gta.core.oracle.OracleShard;
import com.gta.core.plan.PlanItem;
import com.gta.core.spec.Spec;
import com.gta.core.spec.SpecParser;
import com.gta.core.state.WorkState;
import com.gta.core.util.Ids;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Markdown report and PR comment (plan §6, §11.2). Traceability: requirement → scenario → item → status. */
public final class Reporter {
    private final GtaPaths paths;

    public Reporter(GtaPaths paths) {
        this.paths = paths;
    }

    public String markdown(WorkState state, List<PlanItem> plan, Gate.Result gate, boolean prComment) {
        StringBuilder b = new StringBuilder();
        b.append(prComment ? "## gta — behaviour & test report\n\n" : "# gta report\n\n");
        if (gate != null) {
            String icon = switch (gate.decision) {
                case "pass" -> "✅";
                case "concerns" -> "⚠️";
                case "waived" -> "🟡";
                default -> "❌";
            };
            b.append("**Gate:** ")
                    .append(icon)
                    .append(' ')
                    .append(gate.decision)
                    .append(" (base `")
                    .append(gate.base)
                    .append("`, ")
                    .append(gate.checkedScenarios)
                    .append(
                            gate.checkedScenarios == 1
                                    ? " locked scenario checked)\n\n"
                                    : " locked scenarios checked)\n\n");
            if (!gate.failures.isEmpty()) {
                b.append("### Failures\n\n");
                gate.failures.forEach(c -> b.append("- ")
                        .append(c.waived ? "~~" : "")
                        .append('`')
                        .append(c.code)
                        .append("` ")
                        .append(c.target)
                        .append(" — ")
                        .append(c.message)
                        .append(c.waived ? "~~ (waived)" : "")
                        .append('\n'));
                b.append('\n');
            }
            List<Gate.Condition> confirmations = gate.concerns.stream()
                    .filter(c -> c.code.equals(ErrorCode.GATE_NEW_CONFIRMATION.name())
                            || c.code.equals(ErrorCode.GATE_RELOCKED.name()))
                    .toList();
            // a person's decisions on items (a defect confirmed, a spec rejected) are not spec records, so the gate
            // does
            // not see them; this session's are listed with the answers and approvals (an item id always has a '#')
            List<String> decisions = state.newConfirmations.stream()
                    .filter(c -> c.substring(0, Math.max(0, c.indexOf(':'))).contains("#"))
                    .toList();
            if (!confirmations.isEmpty() || !decisions.isEmpty()) {
                b.append("### Human confirmations, approvals and relocks in this change (review them)\n\n");
                confirmations.forEach(c -> b.append("- ")
                        .append(c.target)
                        .append(": ")
                        .append(c.message)
                        .append('\n'));
                decisions.forEach(d -> b.append("- ").append(d).append('\n'));
                b.append('\n');
            }
            List<Gate.Condition> other = gate.concerns.stream()
                    .filter(c -> !confirmations.contains(c))
                    .toList();
            if (!other.isEmpty()) {
                b.append("### Concerns\n\n");
                other.forEach(c -> b.append("- `")
                        .append(c.code)
                        .append("` ")
                        .append(c.target)
                        .append(" — ")
                        .append(c.message)
                        .append('\n'));
                b.append('\n');
            }
        }
        b.append(
                "### Traceability\n\n| Flow | Requirement | Scenario | Source | Item | Status |\n|---|---|---|---|---|---|\n");
        for (Spec spec : specs()) {
            // no working state (e.g. in CI): the committed oracle shard says what is locked; an unreadable one
            // (a merge conflict) is reported in the table, never read as "nothing locked" (plan §10.5)
            Map<String, OracleShard.Entry> shard;
            boolean unreadable = false;
            try {
                shard = OracleShard.read(paths.oracleShard(spec.flowId()));
            } catch (GtaException e) {
                shard = Map.of();
                unreadable = true;
            }
            for (Spec.Requirement r : spec.requirements) {
                for (Spec.Scenario s : r.scenarios) {
                    List<PlanItem> items = plan.stream()
                            .filter(i -> s.id() != null && s.id().equals(i.ref))
                            .toList();
                    if (items.isEmpty()) {
                        String locked = shard.keySet().stream()
                                .filter(k -> s.id() != null && k.startsWith(s.id() + "#"))
                                .findFirst()
                                .orElse(null);
                        b.append("| ")
                                .append(spec.flowId())
                                .append(" | ")
                                .append(r.title)
                                .append(" | ")
                                .append(s.id())
                                .append(' ')
                                .append(s.title)
                                .append(" | ")
                                .append(s.source())
                                .append(" | ")
                                .append(locked == null ? "—" : "`" + locked + "`")
                                .append(" | ")
                                .append(
                                        locked != null
                                                ? "locked"
                                                : unreadable ? "oracle shard unreadable" : spec.status())
                                .append(" |\n");
                    }
                    for (PlanItem i : items) {
                        WorkState.ItemState st = state.items.get(i.id);
                        b.append("| ")
                                .append(spec.flowId())
                                .append(" | ")
                                .append(r.title)
                                .append(" | ")
                                .append(s.id())
                                .append(' ')
                                .append(s.title)
                                .append(" | ")
                                .append(s.source())
                                .append(" | `")
                                .append(i.id)
                                .append("` | ")
                                .append(st == null ? "pending" : st.status.id())
                                .append(" |\n");
                    }
                }
            }
        }
        b.append('\n');
        List<String> findings = new ArrayList<>();
        for (Spec spec : specs()) {
            spec.findings.forEach(
                    f -> findings.add(spec.flowId() + " `" + f.meta.getOr("kind", "finding") + "`: " + f.text));
        }
        if (!findings.isEmpty()) {
            b.append("### Spec findings\n\n");
            findings.forEach(f -> b.append("- ").append(f).append('\n'));
            b.append('\n');
        }
        List<String> escalations = state.items.values().stream()
                .filter(i -> i.status.id().equals("needs-human"))
                .map(i -> "`" + i.id + "` — " + (i.reason == null ? "" : i.reason))
                .toList();
        if (!escalations.isEmpty()) {
            b.append("### Waiting for a human\n\n");
            escalations.forEach(e -> b.append("- ").append(e).append('\n'));
            b.append('\n');
        }
        List<String> defects = state.items.values().stream()
                .filter(i -> i.status.id().equals("defect-found"))
                .map(i -> "`" + i.id + "` — pinned with `@KnownDefect`; details in `.gta/escalations/"
                        + Ids.itemKey(i.id) + ".md`")
                .toList();
        if (!defects.isEmpty()) {
            b.append("### Product defects found\n\n");
            defects.forEach(d -> b.append("- ").append(d).append('\n'));
            b.append('\n');
        }
        List<PlanItem> catching =
                plan.stream().filter(i -> "catching".equals(i.intent)).toList();
        if (!catching.isEmpty()) {
            List<String> hits = catching.stream()
                    .filter(i -> state.items.containsKey(i.id)
                            && state.items.get(i.id).status.id().equals("defect-found"))
                    .map(i -> i.id)
                    .toList();
            b.append("### Catching tests\n\n")
                    .append("Catching hits: ")
                    .append(hits.size())
                    .append(" of ")
                    .append(catching.size())
                    .append(" catching tests failed and were confirmed as defects by a human.\n");
            hits.forEach(h -> b.append("- `").append(h).append("`\n"));
            b.append('\n');
        }
        if (!state.pendingReview.isEmpty()) {
            b.append("### Spec corrections to re-confirm (observed values corrected from actual behaviour)\n\n");
            state.pendingReview.forEach(p -> b.append("- ").append(p).append('\n'));
            b.append('\n');
        }
        b.append(
                "_Generated by gtaw. Expected values come from approved specs; `characterization` tests lock current behaviour only._\n");
        return b.toString();
    }

    private List<Spec> specs() {
        List<Spec> out = new ArrayList<>();
        if (!Files.isDirectory(paths.specs())) {
            return out;
        }
        try (Stream<Path> files = Files.walk(paths.specs())) {
            // a spec without a valid flowId header has no oracle shard and fails lint; it has no traceability row
            files.filter(p -> p.toString().endsWith(".spec.md"))
                    .sorted()
                    .map(SpecParser::parse)
                    .filter(s -> s.flowId() != null
                            && Ids.FLOW_ID.matcher(s.flowId()).matches())
                    .forEach(out::add);
        } catch (IOException e) {
            // no specs
        }
        return out;
    }
}
