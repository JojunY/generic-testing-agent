package com.gta.cli;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gta.core.config.GtaConfig;
import com.gta.core.config.GtaPaths;
import com.gta.core.error.ErrorCode;
import com.gta.core.error.GtaException;
import com.gta.core.util.AtomicFiles;
import com.gta.core.util.Hashes;
import com.gta.core.util.Json;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Installs one platform folder (copilot/ or opencode/, bundled in the jar) into a service repository (plan §11.2).
 * Merges AGENTS.md, .vscode/*.json and opencode.json instead of overwriting them, and records checksums of every managed
 * file in .gta/managed-files.json so upgrades never overwrite local edits. All inputs are read and merged before the first
 * write, and the manifest is written last.
 */
public final class Installer {
    private static final String BEGIN = "<!-- gta:begin -->";
    private static final String END = "<!-- gta:end -->";

    /** Reads VS Code style JSONC (comments, trailing commas); used only to read, never to write. */
    private static final ObjectMapper JSONC = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS, JsonReadFeature.ALLOW_TRAILING_COMMA)
            .build();

    private static final ObjectWriter PRETTY = new ObjectMapper().writerWithDefaultPrettyPrinter();

    private final Path root;
    private final GtaPaths paths;

    public Installer(Path root) {
        this.root = root.toAbsolutePath().normalize();
        this.paths = new GtaPaths(this.root);
    }

    public Map<String, Object> install(
            String platform, String distributionUrl, String distributionSha, boolean upgrade) {
        return install(platform, distributionUrl, distributionSha, upgrade, false);
    }

    /** Path of the optional CI gate workflow ({@code init --ci}); once installed, upgrades keep it current. */
    static final String CI_WORKFLOW = ".github/workflows/gta-gate.yml";

    /**
     * @param ci also install the CI gate workflow; an upgrade keeps it when it was installed before
     */
    public Map<String, Object> install(
            String platform, String distributionUrl, String distributionSha, boolean upgrade, boolean ci) {
        Path managedFile = paths.managedFiles();
        Map<String, Object> managed =
                Files.exists(managedFile) ? Json.read(managedFile, Map.class) : new LinkedHashMap<>();
        if (platform == null) {
            platform = (String) managed.getOrDefault("platform", null);
        }
        if (!"copilot".equals(platform) && !"opencode".equals(platform)) {
            throw new GtaException(
                    ErrorCode.USAGE_INVALID_ARGUMENT,
                    "--platform must be copilot or opencode",
                    "Pick the folder your team uses");
        }
        if (!Files.exists(root.resolve("pom.xml")) && !com.gta.core.profile.PomInfo.isGradleRoot(root)) {
            throw new GtaException(
                    ErrorCode.ENV_UNSUPPORTED_BUILD,
                    "No pom.xml, build.gradle(.kts) or settings.gradle(.kts) in " + root,
                    "Run init in the root of the service's Maven or Gradle build");
        }
        @SuppressWarnings("unchecked")
        Map<String, String> previous = (Map<String, String>) managed.getOrDefault("files", new LinkedHashMap<>());

        // phase 1: compute every write; nothing touches the disk until all inputs parsed (no half-installed repo)
        Map<Path, String> writes = new LinkedHashMap<>();
        Map<String, String> files = new LinkedHashMap<>();
        List<String> written = new ArrayList<>();
        List<String> conflicts = new ArrayList<>();
        Map<String, Object> mergeManually = new LinkedHashMap<>();
        int skillFiles = 0;

        Map<String, String> sources = new LinkedHashMap<>();
        for (String rel : manifest(platform)) {
            sources.put(rel, resource("gta/platform/" + platform + "/" + rel));
        }
        if (ci || previous.containsKey(CI_WORKFLOW)) {
            sources.put(CI_WORKFLOW, ciWorkflow());
        }
        for (Map.Entry<String, String> source : sources.entrySet()) {
            String rel = source.getKey();
            String content = source.getValue();
            switch (rel) {
                case "AGENTS.gta.md" -> {
                    writes.put(root.resolve("AGENTS.md"), mergedAgentsMd(content));
                    written.add("AGENTS.md (gta block)");
                }
                case ".vscode/settings.json", ".vscode/extensions.json", "opencode.json" -> {
                    JsonMerge m = mergedJson(root.resolve(rel), content);
                    if (m.manual() != null) {
                        mergeManually.put(rel, m.manual());
                    } else if (m.content() != null) {
                        writes.put(root.resolve(rel), m.content());
                        written.add(rel + " (merged)");
                    }
                }
                default -> {
                    Path target = root.resolve(rel);
                    String newHash = textHash(content);
                    if (Files.exists(target)) {
                        String current = textHash(target);
                        String recorded = previous.get(rel);
                        if (!current.equals(newHash) && recorded != null && !recorded.equals(current)) {
                            conflicts.add(rel);
                            files.put(rel, recorded);
                            continue;
                        }
                    }
                    writes.put(target, content);
                    files.put(rel, newHash);
                    if (rel.startsWith(".gta/skills/")) {
                        skillFiles++;
                    } else {
                        written.add(rel);
                    }
                }
            }
        }
        if (skillFiles > 0) {
            written.add(".gta/skills/** (" + skillFiles + " files)");
        }
        // The wrapper is always replaced: it pins and verifies the gta-cli jar, so a local edit is never kept silently.
        for (String w : List.of("gtaw", "gtaw.cmd")) {
            String content = resource("gta/wrapper/" + w);
            writes.put(root.resolve(w), content);
            files.put(w, textHash(content));
        }
        String ps1 = resource("gta/wrapper/gtaw-download.ps1");
        writes.put(paths.gta().resolve("wrapper/gtaw-download.ps1"), ps1);
        files.put(".gta/wrapper/gtaw-download.ps1", textHash(ps1));
        writes.put(paths.wrapperProperties(), wrapperProperties(distributionUrl, distributionSha));

        // managed files the new version no longer ships: remove them if untouched, report them if edited locally
        List<Path> removals = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<String> obsoleteKept = new ArrayList<>();
        for (Map.Entry<String, String> old : previous.entrySet()) {
            Path target = root.resolve(old.getKey());
            if (files.containsKey(old.getKey()) || !Files.exists(target)) {
                continue;
            }
            if (textHash(target).equals(old.getValue())) {
                removals.add(target);
                removed.add(old.getKey());
            } else {
                obsoleteKept.add(old.getKey());
            }
        }
        gitignoreUpdate().ifPresent(text -> writes.put(root.resolve(".gitignore"), text));

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaVersion", "1.0");
        manifest.put("platform", platform);
        manifest.put("version", GtaCli.version());
        manifest.put("files", files);

        // phase 2: write; the manifest goes last so an interrupted install is detected as "not recorded" next time
        writes.forEach(AtomicFiles::write);
        for (Path obsolete : removals) {
            try {
                Files.delete(obsolete);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        root.resolve("gtaw").toFile().setExecutable(true);
        Json.writeAtomic(managedFile, manifest);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("result", (upgrade ? "upgraded" : "installed") + " gta " + GtaCli.version() + " for " + platform);
        out.put("written", written);
        if (!conflicts.isEmpty()) {
            out.put("conflicts", conflicts);
            out.put(
                    "hint",
                    "These managed files were edited locally and were not overwritten; diff them against the new version");
        }
        if (!removed.isEmpty()) {
            out.put("removed", removed);
        }
        if (!obsoleteKept.isEmpty()) {
            out.put("obsoleteKept", obsoleteKept);
            out.put(
                    "obsoleteHint",
                    "These files are no longer shipped by gta but were edited locally; delete them when you no longer need them");
        }
        if (!mergeManually.isEmpty()) {
            out.put("mergeManually", mergeManually);
            out.put(
                    "mergeHint",
                    "These files contain comments, so gta did not rewrite them; add the listed keys yourself");
        }
        out.put(
                "next",
                List.of(
                        "Set distributionUrl / distributionSha256Sum in .gta/wrapper/gta-wrapper.properties to the Nexus jar",
                        "Add com.gta:gta-junit (test scope) to the build file, or let the first foundation item do it",
                        "Optional: add CODEOWNERS for .gta/** and the CI gate (init --ci, docs/guides/ci-integration.md)",
                        "Commit, then developers type /gta in Copilot Chat or OpenCode"));
        return out;
    }

    /**
     * The gate workflow for this repository: the service module's report folders and the build tool's command, with
     * its wrapper when there is one.
     */
    String ciWorkflow() {
        GtaConfig config;
        try {
            config = GtaConfig.load(paths);
        } catch (GtaException e) {
            config = new GtaConfig();
        }
        GtaPaths service = paths.withModule(config.build.module); // "./order-api/" is order-api, as everywhere
        String module = service.module();
        boolean gradle = com.gta.core.run.GradleRunner.selected(service, config);
        String reports;
        String build;
        if (gradle) {
            reports = "--reports " + GtaPaths.inModule(module, "build/test-results/test");
            build = (Files.exists(root.resolve("gradlew")) ? "./gradlew" : "gradle") + " --console=plain "
                    + com.gta.core.run.GradleRunner.testTask(module);
        } else {
            String target = GtaPaths.inModule(module, "target");
            reports = "--reports " + target + "/surefire-reports --reports " + target + "/failsafe-reports";
            build = (Files.exists(root.resolve("mvnw")) ? "./mvnw" : "mvn") + " -B verify";
        }
        return com.gta.core.brief.BriefWriter.template("gta-gate.yml.tmpl")
                .replace("{{reports}}", reports)
                .replace("{{build}}", build)
                .replace("{{cache}}", gradle ? "gradle" : "maven");
    }

    private String wrapperProperties(String distributionUrl, String distributionSha) {
        Map<String, String> p = new TreeMap<>(wrapperValues(paths.wrapperProperties()));
        p.put("version", GtaCli.version());
        if (distributionUrl != null) {
            p.put("distributionUrl", distributionUrl);
        }
        if (distributionSha != null) {
            p.put("distributionSha256Sum", distributionSha);
        }
        p.putIfAbsent(
                "distributionUrl",
                "https://nexus.example.com/repository/maven-releases/com/gta/gta-cli/" + GtaCli.version() + "/gta-cli-"
                        + GtaCli.version() + ".jar");
        StringBuilder sb = new StringBuilder(
                "# gta wrapper: which gta-cli jar to download (from the company Nexus) and its sha256\n");
        p.forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        return sb.toString();
    }

    /**
     * The wrapper's properties as gtaw and gtaw.cmd read them: {@code key=value} lines taken as written, without the
     * escapes of {@link java.util.Properties} (a backslash stays a backslash); the last line of a key wins.
     */
    static Map<String, String> wrapperValues(Path file) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!Files.exists(file)) {
            return out;
        }
        try {
            for (String line : Files.readAllLines(file, java.nio.charset.StandardCharsets.UTF_8)) {
                int eq = line.indexOf('=');
                if (eq > 0 && !line.strip().startsWith("#")) {
                    out.put(
                            line.substring(0, eq).strip(),
                            line.substring(eq + 1).strip());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    private List<String> manifest(String platform) {
        String text = resource("gta/platform/" + platform + "/gta-manifest.txt");
        List<String> out = new ArrayList<>();
        for (String line : text.split("\\R")) {
            if (!line.isBlank() && !line.startsWith("#")) {
                out.add(line.trim());
            }
        }
        return out;
    }

    private String mergedAgentsMd(String block) {
        Path agents = root.resolve("AGENTS.md");
        String wrapped = BEGIN + "\n" + block.strip() + "\n" + END;
        String current = read(agents).orElse("");
        int b = current.indexOf(BEGIN);
        int e = current.indexOf(END);
        boolean oneBlock = b >= 0 && e > b && current.lastIndexOf(BEGIN) == b && current.lastIndexOf(END) == e;
        if (oneBlock) {
            return current.substring(0, b) + wrapped + current.substring(e + END.length());
        }
        if (b >= 0 || e >= 0) {
            // replacing between mismatched markers could delete the team's own text
            throw new GtaException(
                    ErrorCode.CONFIG_INVALID,
                    "AGENTS.md has a damaged gta block (" + BEGIN + " and " + END + " must appear once each, in order)",
                    "Fix or remove the gta block in AGENTS.md by hand and re-run init; nothing was written");
        }
        return (current.isBlank() ? "# AGENTS.md\n\n" : current.stripTrailing() + "\n\n") + wrapped + "\n";
    }

    /** Result of merging gta keys into a JSON settings file: new content, nothing to do (both null), or keys to add by hand. */
    record JsonMerge(String content, JsonNode manual) {}

    /**
     * Deep-merges gta's keys into a JSON/JSONC settings file. Plain JSON is rewritten (only when something changes); a file
     * with comments or trailing commas is never rewritten, because that would delete the team's comments.
     */
    JsonMerge mergedJson(Path target, String incoming) {
        try {
            JsonNode add = Json.MAPPER.readTree(incoming);
            // a file saved by PowerShell 5.1 or Notepad starts with a BOM, which VS Code and OpenCode accept
            Optional<String> text = read(target).map(t -> t.startsWith("\uFEFF") ? t.substring(1) : t);
            if (text.isEmpty() || text.get().isBlank()) {
                return new JsonMerge(PRETTY.writeValueAsString(add) + "\n", null);
            }
            JsonNode base;
            boolean plainJson;
            try {
                base = Json.MAPPER.readTree(text.get());
                plainJson = true;
            } catch (IOException notPlain) {
                base = JSONC.readTree(text.get());
                plainJson = false;
            }
            if (!(base instanceof ObjectNode baseObject)) {
                throw new GtaException(
                        ErrorCode.CONFIG_INVALID, target + " is not a JSON object", "Fix the file and re-run init");
            }
            ObjectNode merged = baseObject.deepCopy();
            boolean clean = merge(merged, add);
            if (merged.equals(baseObject) && clean) {
                return new JsonMerge(null, null);
            }
            return plainJson && clean
                    ? new JsonMerge(PRETTY.writeValueAsString(merged) + "\n", null)
                    : new JsonMerge(null, add);
        } catch (IOException e) {
            throw new GtaException(
                    ErrorCode.CONFIG_INVALID,
                    "Cannot merge " + target + ": " + e.getMessage(),
                    "Fix the JSON file and re-run init; nothing was written");
        }
    }

    /**
     * The hash of a managed file, line ends ignored: git on Windows checks text files out with CRLF (core.autocrlf),
     * which is not a local edit.
     */
    static String textHash(String text) {
        return Hashes.sha256(text.replace("\r\n", "\n"));
    }

    static String textHash(Path file) {
        return textHash(read(file).orElseThrow());
    }

    /**
     * Adds gta's keys to {@code base}; false when a team value has another shape than gta's (e.g. {@code "bash": "ask"}
     * against gta's rules object): that value is kept and the keys are left to the person, since replacing it would
     * silently change the team's setting.
     */
    static boolean merge(ObjectNode base, JsonNode add) {
        boolean clean = true;
        Iterator<Map.Entry<String, JsonNode>> it = add.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode existing = base.get(e.getKey());
            if (existing instanceof ObjectNode o && e.getValue().isObject()) {
                clean &= merge(o, e.getValue());
            } else if (existing != null
                    && (existing.isContainerNode() || e.getValue().isContainerNode())
                    && existing.getNodeType() != e.getValue().getNodeType()) {
                clean = false;
            } else if (existing instanceof ArrayNode a && e.getValue().isArray()) {
                for (JsonNode v : e.getValue()) {
                    boolean present = false;
                    for (JsonNode x : a) {
                        present |= x.equals(v);
                    }
                    if (!present) {
                        a.add(v);
                    }
                }
            } else {
                base.set(e.getKey(), e.getValue());
            }
        }
        return clean;
    }

    private Optional<String> gitignoreUpdate() {
        String text = read(root.resolve(".gitignore")).orElse("");
        if (text.lines()
                .anyMatch(l -> l.strip().equals(".gta/work/") || l.strip().equals(".gta/work"))) {
            return Optional.empty();
        }
        return Optional.of(text.stripTrailing() + (text.isBlank() ? "" : "\n")
                + "\n# gta working state (rebuildable)\n.gta/work/\n");
    }

    private static Optional<String> read(Path file) {
        try {
            return Files.exists(file) ? Optional.of(Files.readString(file, StandardCharsets.UTF_8)) : Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String resource(String path) {
        try (InputStream in = Installer.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new GtaException(
                        ErrorCode.INTERNAL_ERROR,
                        "Missing bundled resource " + path,
                        "Rebuild gta-cli after generating copilot/ and opencode/");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
