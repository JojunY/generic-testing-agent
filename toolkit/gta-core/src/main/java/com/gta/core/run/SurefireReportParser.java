package com.gta.core.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.gta.core.error.ErrorCode;
import com.gta.core.error.GtaException;
import com.gta.core.util.Json;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/** Parses Surefire/Failsafe XML and merges gta-junit scenario tags (target/gta-results/*.jsonl). */
public final class SurefireReportParser {
    private SurefireReportParser() {}

    /** Strict parse: an unreadable report fails the run instead of silently dropping its tests (fail closed). */
    public static List<TestOutcome> parse(List<Path> reportDirs, Path gtaResultsDir) {
        return parse(reportDirs, gtaResultsDir, false);
    }

    /**
     * @param tolerateUnreadable true after a timeout, when the killed test JVM may have left a truncated report
     */
    public static List<TestOutcome> parse(List<Path> reportDirs, Path gtaResultsDir, boolean tolerateUnreadable) {
        Map<String, JsonNode> tagged = readGtaResults(gtaResultsDir);
        List<TestOutcome> out = new ArrayList<>();
        for (Path dir : reportDirs) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> files = Files.list(dir)) {
                for (Path f : files.filter(p -> String.valueOf(p.getFileName()).startsWith("TEST-")
                                && p.toString().endsWith(".xml"))
                        .sorted()
                        .toList()) {
                    try {
                        out.addAll(parseFile(f));
                    } catch (GtaException unreadable) {
                        if (!tolerateUnreadable) {
                            throw unreadable;
                        }
                    }
                }
            } catch (IOException e) {
                // a missing report directory simply yields no cases
            }
        }
        for (TestOutcome c : out) {
            JsonNode n = tagged.get(c.className + "#" + c.method);
            if (n == null) {
                // Gradle reports a test by its display name, not its method name
                n = tagged.get(c.className + "|" + c.method);
                if (n == AMBIGUOUS) {
                    n = null;
                }
                if (n != null) {
                    c.method = n.path("method").asText(c.method);
                }
            }
            if (n == null) {
                // a Cucumber scenario: reports name it after the scenario, under the suite's simple name or the feature
                n = tagged.get(FEATURE_KEY + c.method);
                if (n == AMBIGUOUS) {
                    n = null;
                }
                if (n != null) {
                    c.className = n.path("className").asText(c.className);
                }
            }
            if (n != null) {
                n.path("tags").forEach(t -> c.tags.add(t.asText()));
                c.displayName = n.path("displayName").asText(null);
                // a failure in the report is never turned into a pass (parameterized invocations share one key)
                boolean failedInReport = "failed".equals(c.outcome) || "error".equals(c.outcome);
                if ("known-defect".equals(n.path("outcome").asText()) && !failedInReport) {
                    c.outcome = "known-defect";
                    c.message = n.path("message").asText(c.message); // names the fingerprint it still fails with
                }
                if (n.path("pinned").asBoolean(false)) {
                    // a pinned scenario gta-junit ran and judged against its fingerprint (KnownDefects): its verdict
                    // wins, a pass included (a fixed defect fails the item until the pin is removed)
                    String verdict = n.path("outcome").asText();
                    if (verdict.equals("known-defect") || verdict.equals("failed")) {
                        c.outcome = verdict;
                        c.message = n.path("message").asText(c.message);
                        if (verdict.equals("failed") && c.failureType == null) {
                            c.failureType = "java.lang.AssertionError";
                        }
                    }
                }
            }
        }
        return out;
    }

    static List<TestOutcome> parseFile(Path file) {
        List<TestOutcome> out = new ArrayList<>();
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Document doc = f.newDocumentBuilder().parse(file.toFile());
            NodeList cases = doc.getElementsByTagName("testcase");
            for (int i = 0; i < cases.getLength(); i++) {
                Element e = (Element) cases.item(i);
                TestOutcome c = new TestOutcome();
                c.className = e.getAttribute("classname");
                c.method = methodName(e.getAttribute("name"));
                c.outcome = "passed";
                Element failure = first(e, "failure");
                Element error = first(e, "error");
                if (first(e, "skipped") != null) {
                    c.outcome = "skipped";
                } else if (failure != null || error != null) {
                    Element x = failure != null ? failure : error;
                    c.failureType = x.getAttribute("type");
                    // Surefire writes <failure> for assertion errors only; Gradle writes it for every throwable, so a
                    // <failure> of an exception type (NullPointerException in setup) or a JVM error
                    // (ExceptionInInitializerError, NoClassDefFoundError) is an error
                    c.outcome = failure != null && !isExceptionOrJvmError(c.failureType) ? "failed" : "error";
                    c.message = withoutTypePrefix(x.getAttribute("message"), c.failureType);
                    c.stack = x.getTextContent();
                }
                out.add(c);
            }
        } catch (IOException | ParserConfigurationException | SAXException e) {
            throw new GtaException(
                    ErrorCode.ENV_TEST_REPORTS_UNUSABLE,
                    "Cannot read " + file.getFileName() + ": " + e.getMessage(),
                    "Run the command again; if it repeats, look for a test that kills the JVM (System.exit, OOM)");
        }
        return out;
    }

    private static boolean isExceptionOrJvmError(String type) {
        return type.endsWith("Exception")
                || (type.startsWith("java.lang.")
                        && type.endsWith("Error")
                        && !type.equals("java.lang.AssertionError"));
    }

    /**
     * The exception's own message. Gradle's report puts "type: " in front of it, Surefire's does not; fingerprints are
     * computed from the bare message on both sides. Gradle reports an exception without a message by its type alone,
     * which gta-junit reads as no message.
     */
    static String withoutTypePrefix(String message, String type) {
        if (message != null && type != null && !type.isEmpty()) {
            if (message.equals(type)) {
                return "";
            }
            if (message.startsWith(type + ": ")) {
                return message.substring(type.length() + 2);
            }
        }
        return message;
    }

    /**
     * The plain method name of a reported test case. Surefire appends the parameter types and, for parameterized or
     * repeated tests, the invocation index ({@code shouldX(String)[2]}); gta-junit reports the plain name.
     */
    static String methodName(String reported) {
        int cut = reported.length();
        for (char c : new char[] {'(', '['}) {
            int i = reported.indexOf(c);
            if (i > 0 && i < cut) {
                cut = i;
            }
        }
        return reported.substring(0, cut).strip();
    }

    private static Element first(Element parent, String tag) {
        NodeList list = parent.getChildNodes();
        for (int i = 0; i < list.getLength(); i++) {
            Node n = list.item(i);
            if (n instanceof Element el && el.getTagName().equals(tag)) {
                return el;
            }
        }
        return null;
    }

    /** Key of a Cucumber scenario's result: its name, as the reports print it. */
    static final String FEATURE_KEY = "feature|";

    private static final JsonNode AMBIGUOUS = com.fasterxml.jackson.databind.node.NullNode.getInstance();

    static Map<String, JsonNode> readGtaResults(Path dir) {
        Map<String, JsonNode> out = new HashMap<>();
        if (dir == null || !Files.isDirectory(dir)) {
            return out;
        }
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".jsonl")).toList()) {
                for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    if (line.isBlank()) {
                        continue;
                    }
                    try {
                        JsonNode n = Json.MAPPER.readTree(line);
                        out.put(
                                n.path("className").asText() + "#"
                                        + n.path("method").asText(),
                                n);
                        if (n.hasNonNull("feature")) {
                            // reports name a scenario only: a name two scenarios share is never guessed (it would
                            // give one scenario's result to the other); such a case is left untagged
                            out.merge(
                                    FEATURE_KEY + methodName(n.path("method").asText()),
                                    n,
                                    (a, b) -> a != AMBIGUOUS
                                                    && a.path("feature").equals(b.path("feature"))
                                                    && a.path("className").equals(b.path("className"))
                                            ? b // the same scenario recorded again: the last run counts
                                            : AMBIGUOUS);
                        }
                        if (n.hasNonNull("displayName")) {
                            // two methods may share a display name (or its part before "("): never guessed either
                            out.merge(
                                    n.path("className").asText() + "|"
                                            + methodName(n.path("displayName").asText()),
                                    n,
                                    (a, b) -> a != AMBIGUOUS && a.path("method").equals(b.path("method"))
                                            ? a
                                            : AMBIGUOUS);
                        }
                    } catch (IOException truncated) {
                        // one bad line (e.g. the last one of a killed JVM) must not drop the others
                    }
                }
            }
        } catch (IOException e) {
            // listener output is optional
        }
        return out;
    }
}
