package com.gta.core.oracle;

import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.printer.configuration.DefaultConfigurationOption;
import com.github.javaparser.printer.configuration.DefaultPrinterConfiguration;
import com.github.javaparser.printer.configuration.PrinterConfiguration;
import com.gta.core.profile.JavaIndex;
import com.gta.core.util.Hashes;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Extracts the oracle of a scenario's test methods (methods tagged {@code @Tag("scenario:<id>")}):
 * assertion statements, the expected-value tokens inside them, and a hash of everything else that is "watched"
 * (inputs, setup, referenced fixture files). Used for the THEN-literal check and the oracle lock (plan §5.3). A scenario
 * no test method carries is looked up in the Cucumber features of the test resources ({@link FeatureScanner}).
 */
public final class AssertionScanner {
    private static final Set<String> ASSERTION_CALLS = Set.of(
            "isEqualTo",
            "isNotEqualTo",
            "containsExactly",
            "containsExactlyInAnyOrder",
            "containsInAnyOrder", // Beam PAssert, Hamcrest
            "containsEntry",
            "contains",
            "hasSize",
            "hasStatus",
            "andExpect",
            "statusCode",
            "expectStatus",
            "expectBody",
            "isEqualByComparingTo",
            "hasFieldOrPropertyWithValue",
            "isTrue",
            "isFalse",
            "isNull",
            "isNotNull",
            "isEmpty",
            "isNotEmpty",
            "isPresent",
            "hasMessage",
            "hasMessageContaining",
            "isInstanceOf",
            "matches",
            "startsWith",
            "endsWith",
            "satisfies",
            "hasValue",
            "isZero",
            "isPositive");
    static final Map<String, String> STATUS_NAMES = Map.ofEntries(
            Map.entry("OK", "200"),
            Map.entry("CREATED", "201"),
            Map.entry("ACCEPTED", "202"),
            Map.entry("NO_CONTENT", "204"),
            Map.entry("BAD_REQUEST", "400"),
            Map.entry("UNAUTHORIZED", "401"),
            Map.entry("FORBIDDEN", "403"),
            Map.entry("NOT_FOUND", "404"),
            Map.entry("CONFLICT", "409"),
            Map.entry("UNPROCESSABLE_ENTITY", "422"),
            Map.entry("UNPROCESSABLE_CONTENT", "422"),
            Map.entry("TOO_MANY_REQUESTS", "429"),
            Map.entry("INTERNAL_SERVER_ERROR", "500"),
            Map.entry("BAD_GATEWAY", "502"),
            Map.entry("SERVICE_UNAVAILABLE", "503"),
            Map.entry("GATEWAY_TIMEOUT", "504"));
    private static final Map<String, String> STATUS_MATCHERS = Map.ofEntries(
            Map.entry("isOk", "200"),
            Map.entry("isCreated", "201"),
            Map.entry("isAccepted", "202"),
            Map.entry("isNoContent", "204"),
            Map.entry("isBadRequest", "400"),
            Map.entry("isUnauthorized", "401"),
            Map.entry("isForbidden", "403"),
            Map.entry("isNotFound", "404"),
            Map.entry("isConflict", "409"),
            Map.entry("isUnprocessableEntity", "422"),
            Map.entry("isInternalServerError", "500"),
            Map.entry("isServiceUnavailable", "503"),
            Map.entry("isGatewayTimeout", "504"));

    /** Assertions that state a boolean expected value without a literal. */
    private static final Map<String, String> BOOLEAN_MATCHERS =
            Map.of("isTrue", "true", "assertTrue", "true", "isFalse", "false", "assertFalse", "false");

    /**
     * The names an assertion statement may use for a THEN value instead of the value itself: {@code NOT_FOUND} and
     * {@code isNotFound(} for {@code 404}, {@code isTrue(} for {@code true}.
     */
    static List<String> namesOf(String value) {
        List<String> out = new ArrayList<>();
        STATUS_NAMES.forEach((name, code) -> {
            if (code.equals(value)) {
                out.add(name);
            }
        });
        STATUS_MATCHERS.forEach((matcher, code) -> {
            if (code.equals(value)) {
                out.add(matcher + "(");
            }
        });
        BOOLEAN_MATCHERS.forEach((matcher, bool) -> {
            if (bool.equals(value)) {
                out.add(matcher + "(");
            }
        });
        return out;
    }

    /** Calls whose arguments are a wait bound or a timeout: not expected values, and not locked (plan §5.3 item 3). */
    private static final Set<String> WAIT_CALLS =
            Set.of("during", "pollDelay", "pollInterval", "timeout", "assertTimeout", "assertTimeoutPreemptively");

    /** Awaitility's bounds; Mockito's {@code atMost(1)} and {@code atLeast(3)} are call counts, expected values. */
    private static final Set<String> AWAIT_BOUNDS = Set.of("atMost", "atLeast");

    /** A duration factory is a wait only when passed to a wait: {@code isEqualTo(Duration.ofMinutes(30))} asserts. */
    private static final Set<String> DURATION_FACTORIES =
            Set.of("ofNanos", "ofMillis", "ofSeconds", "ofMinutes", "ofHours");

    /**
     * A literal or a constant passed straight to a wait or timeout, such as the 5 of {@code atMost(5, SECONDS)} or of
     * {@code atMost(Duration.ofSeconds(5))}.
     */
    static boolean isDuration(Expression e) {
        if (!(e.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || call.getArguments().stream().noneMatch(a -> a == e)) {
            return false;
        }
        String name = call.getNameAsString();
        return WAIT_CALLS.contains(name)
                || (AWAIT_BOUNDS.contains(name)
                        && (call.getArguments().size() == 2
                                || (e instanceof MethodCallExpr f && DURATION_FACTORIES.contains(f.getNameAsString()))))
                || (DURATION_FACTORIES.contains(name) && isDuration(call));
    }

    private static final Set<String> STIMULUS_CALLS = Set.of(
            "perform",
            "post",
            "get",
            "put",
            "patch",
            "delete",
            "head",
            "options",
            "request",
            "multipart",
            "content",
            "contentType",
            "accept",
            "header",
            "headers",
            "param",
            "params",
            "queryParam",
            "cookie",
            "uri",
            "body",
            "bodyValue",
            "exchange",
            "postForEntity",
            "postForObject",
            "getForEntity",
            "getForObject",
            "send",
            "convertAndSend",
            "publish",
            "publishEvent",
            "document",
            "documentName",
            "variable",
            "launchJob",
            "launchStep",
            "given",
            "when");

    /** Oracle view of one scenario's tests. */
    public record ScenarioOracle(
            int methods, List<String> assertionStatements, Set<String> tokens, String watchedHash) {
        public boolean found() {
            return methods > 0;
        }
    }

    private AssertionScanner() {}

    public static ScenarioOracle scan(Path testFile, String scenarioId, Path testResources) {
        ScenarioOracle java = scanJava(testFile, scenarioId, testResources);
        if (java.found() || scenarioId == null || testResources == null) {
            return java;
        }
        ScenarioOracle feature = FeatureScanner.scan(testResources, scenarioId);
        return feature.found() ? feature : java;
    }

    static ScenarioOracle scanJava(Path testFile, String scenarioId, Path testResources) {
        if (!Files.exists(testFile)) {
            return new ScenarioOracle(0, List.of(), Set.of(), "");
        }
        ParseResult<CompilationUnit> parsed;
        try {
            parsed = JavaIndex.parser().parse(testFile);
        } catch (IOException e) {
            return new ScenarioOracle(0, List.of(), Set.of(), "");
        }
        if (parsed.getResult().isEmpty()) {
            return new ScenarioOracle(0, List.of(), Set.of(), "");
        }
        CompilationUnit cu = parsed.getResult().get();
        // a longer wait or timeout is a normal repair (plan §5.3 item 3): it is neither locked nor a watched input
        cu.findAll(LiteralExpr.class).stream()
                .filter(AssertionScanner::isDuration)
                .forEach(lit -> lit.replace(new NameExpr("duration")));
        Map<String, String> constants = constants(cu);
        Map<String, Expression> constantLiterals = constantLiterals(cu);
        List<String> statements = new ArrayList<>();
        Set<String> tokens = new LinkedHashSet<>();
        StringBuilder watched = new StringBuilder();
        int methods = 0;
        Set<String> called = new LinkedHashSet<>();
        for (MethodDeclaration m : cu.findAll(MethodDeclaration.class)) {
            if (!isTest(m) || (scenarioId != null && !tags(m).contains("scenario:" + scenarioId))) {
                continue;
            }
            methods++;
            for (AnnotationExpr a : m.getAnnotations()) {
                String n = a.getNameAsString();
                if (n.equals("CsvSource") || n.equals("ValueSource")) {
                    // the rows of a parameterized test hold its expected values: locked, and THEN values
                    statements.add(normalize(a));
                    collectTokens(a, constants, tokens);
                    a.findAll(StringLiteralExpr.class).forEach(x -> csvCells(x.asString(), tokens));
                    a.findAll(TextBlockLiteralExpr.class).forEach(x -> csvCells(x.asString(), tokens));
                } else if (n.equals("MethodSource")) {
                    // the provider's arguments are inputs: watched like a helper; no name means the test's own
                    List<StringLiteralExpr> names = a.findAll(StringLiteralExpr.class);
                    if (names.isEmpty()) {
                        called.add(m.getNameAsString());
                    }
                    names.forEach(x -> called.add(x.getValue()));
                }
            }
            m.findAll(MethodCallExpr.class).stream()
                    .filter(c -> c.getScope().isEmpty() || c.getScope().get().isThisExpr())
                    .forEach(c -> called.add(c.getNameAsString()));
            for (ExpressionStmt stmt : m.findAll(ExpressionStmt.class)) {
                if (isAssertion(stmt)) {
                    // a MockMvc/RestTestClient chain mixes the stimulus and the expectations in one statement:
                    // only the assertion fragments are locked; the rest of the statement is an input (watched)
                    String rest = normalize(stmt);
                    for (MethodCallExpr fragment : assertionFragments(stmt)) {
                        String f = fragment.getNameAsString() + "("
                                + fragment.getArguments().stream()
                                        .map(AssertionScanner::normalize)
                                        .reduce((a, b) -> a + "," + b)
                                        .orElse("")
                                + ")";
                        statements.add(lockedText(fragment, constantLiterals));
                        rest = rest.replace(f, "");
                    }
                    watched.append(rest);
                    collectTokens(stmt, constants, tokens);
                } else {
                    watched.append(normalize(stmt));
                }
            }
            // every string of the method, its annotations (@Sql) included, may name a fixture
            for (StringLiteralExpr s : m.findAll(StringLiteralExpr.class)) {
                hashResource(s.getValue(), testResources, watched);
            }
        }
        // setup methods, the helpers the tests call (one level) and fields belong to the inputs of the scenario
        for (MethodDeclaration m : cu.findAll(MethodDeclaration.class)) {
            boolean helper = !isTest(m) && called.contains(m.getNameAsString());
            if (helper
                    || m.getAnnotationByName("BeforeEach").isPresent()
                    || m.getAnnotationByName("BeforeAll").isPresent()) {
                watched.append(normalize(m));
                m.findAll(StringLiteralExpr.class).forEach(x -> hashResource(x.getValue(), testResources, watched));
            }
        }
        cu.findAll(FieldDeclaration.class).forEach(f -> watched.append(normalize(f)));
        // fixtures named by the class's annotations (a class-level @Sql) or by its constants
        cu.findAll(com.github.javaparser.ast.body.ClassOrInterfaceDeclaration.class)
                .forEach(c -> c.getAnnotations()
                        .forEach(a -> a.findAll(StringLiteralExpr.class)
                                .forEach(x -> hashResource(x.getValue(), testResources, watched))));
        cu.findAll(FieldDeclaration.class)
                .forEach(f -> f.findAll(StringLiteralExpr.class)
                        .forEach(x -> hashResource(x.getValue(), testResources, watched)));
        return new ScenarioOracle(methods, statements, tokens, Hashes.shortSha(watched.toString()));
    }

    /** The cells of {@code @CsvSource} rows, without the quotes of a quoted cell. */
    static void csvCells(String rows, Set<String> tokens) {
        for (String cell : rows.split("[,\n]")) {
            String value = cell.strip().replaceAll("^'(.*)'$", "$1");
            if (!value.isEmpty()) {
                tokens.add(value);
            }
        }
    }

    static boolean isTest(MethodDeclaration m) {
        return m.getAnnotations().stream().anyMatch(a -> {
            String n = a.getNameAsString();
            return n.equals("Test")
                    || n.equals("ParameterizedTest")
                    || n.equals("RepeatedTest")
                    || n.equals("TestFactory");
        });
    }

    static Set<String> tags(MethodDeclaration m) {
        Set<String> tags = new LinkedHashSet<>();
        for (AnnotationExpr a : m.getAnnotations()) {
            if (a.getNameAsString().equals("Tag") || a.getNameAsString().equals("Tags")) {
                a.findAll(StringLiteralExpr.class).forEach(s -> tags.add(s.getValue()));
            }
        }
        return tags;
    }

    static boolean isAssertionCall(MethodCallExpr c) {
        String n = c.getNameAsString();
        return n.startsWith("assert")
                || n.startsWith("verify")
                || ASSERTION_CALLS.contains(n)
                || STATUS_MATCHERS.containsKey(n);
    }

    /**
     * An assertion call, or a stimulus-named call made after {@code then()}: REST Assured's
     * {@code then().body("status", equalTo("PENDING"))} is an expectation, not a request body.
     */
    static boolean isExpectationCall(MethodCallExpr c) {
        return isAssertionCall(c) || (STIMULUS_CALLS.contains(c.getNameAsString()) && afterThen(c));
    }

    /** A REST Assured {@code body(...)} chained on another expectation is part of that one's locked text. */
    private static boolean chainedOnExpectation(MethodCallExpr call) {
        Optional<Expression> scope = call.getScope();
        while (scope.isPresent() && scope.get() instanceof MethodCallExpr s) {
            if (isExpectationCall(s)) {
                return true;
            }
            scope = s.getScope();
        }
        return false;
    }

    static boolean afterThen(MethodCallExpr call) {
        Optional<Expression> scope = call.getScope();
        while (scope.isPresent() && scope.get() instanceof MethodCallExpr s) {
            if (s.getNameAsString().equals("then")) {
                return true;
            }
            scope = s.getScope();
        }
        return false;
    }

    static boolean isAssertion(Statement stmt) {
        return stmt.findAll(MethodCallExpr.class).stream().anyMatch(AssertionScanner::isExpectationCall);
    }

    /** Outermost assertion calls of a statement (an assertion nested in another one's arguments belongs to it). */
    static List<MethodCallExpr> assertionFragments(Statement stmt) {
        List<MethodCallExpr> out = new ArrayList<>();
        for (MethodCallExpr c : stmt.findAll(MethodCallExpr.class)) {
            if (isExpectationCall(c)
                    && !inArgumentsOf(c, AssertionScanner::isAssertionCall)
                    && (isAssertionCall(c) || !chainedOnExpectation(c))) {
                out.add(c);
            }
        }
        return out;
    }

    /**
     * The text an assertion is locked by (plan §5.3): the assertion with the subject it is chained on, from the nearest
     * {@code assert…}, {@code verify…} or {@code expect…} call ({@code assertThat(r.status()).isEqualTo(503)}), and the
     * calls that follow it without being assertions themselves, which state what is verified
     * ({@code verify(producer).send("orders", payload)}, {@code statusCode(201).body("status", equalTo("X"))}). A
     * constant of the test class is replaced by its value: {@code isEqualTo(MSG)} is {@code isEqualTo("Order not
     * found")}, so changing the constant changes the assertion. AssertJ's BDD {@code then(o.status()).isEqualTo(…)}
     * keeps its subject like {@code assertThat}; a Reactor script {@code StepVerifier.create(flux).expectNext("X")
     * .verifyComplete()} is locked whole, since its steps before the final {@code verify…} are the expectations.
     */
    static String lockedText(MethodCallExpr fragment, Map<String, Expression> literals) {
        Expression whole = fragment;
        while (whole.getParentNode().orElse(null) instanceof MethodCallExpr next
                && next.getScope().orElse(null) == whole
                && !isAssertionCall(next)) {
            whole = next;
        }
        MethodCallExpr subject = fragment;
        for (Expression e = fragment;
                e instanceof MethodCallExpr call;
                e = call.getScope().orElse(null)) {
            String n = call.getNameAsString();
            if (n.startsWith("assert")
                    || n.startsWith("verify")
                    || n.startsWith("expect")
                    || (n.equals("then") && call.getArguments().isNonEmpty())) {
                subject = call;
                break;
            }
        }
        String text = normalize(withConstantValues(whole, literals));
        boolean script = subject.getNameAsString().startsWith("verify")
                && subject.getScope().orElse(null) instanceof MethodCallExpr;
        String before = script
                ? ""
                : subject.getScope()
                        .map(scope -> normalize(withConstantValues(scope, literals)) + ".")
                        .orElse("");
        return text.startsWith(before) ? text.substring(before.length()) : text;
    }

    /** True when the node sits inside the arguments (not the scope) of an enclosing call matching the predicate. */
    static boolean inArgumentsOf(Node node, Predicate<MethodCallExpr> predicate) {
        Node child = node;
        Optional<Node> parent = node.getParentNode();
        while (parent.isPresent() && !(parent.get() instanceof Statement)) {
            if (parent.get() instanceof MethodCallExpr call && predicate.test(call)) {
                Node c = child;
                if (call.getArguments().stream().anyMatch(a -> a == c)) {
                    return true;
                }
            }
            child = parent.get();
            parent = child.getParentNode();
        }
        return false;
    }

    /** Request-building calls: their arguments are inputs (stimulus), not expected values. */
    static boolean inStimulus(Node node) {
        Node child = node;
        Optional<Node> parent = node.getParentNode();
        while (parent.isPresent() && !(parent.get() instanceof Statement)) {
            if (parent.get() instanceof MethodCallExpr call) {
                Node c = child;
                boolean inArgs = call.getArguments().stream().anyMatch(a -> a == c);
                if (inArgs && isAssertionCall(call)) {
                    return false; // expected side wins, e.g. andExpect(content().string("x"))
                }
                if (inArgs && STIMULUS_CALLS.contains(call.getNameAsString()) && !verified(call)) {
                    return true;
                }
            }
            child = parent.get();
            parent = child.getParentNode();
        }
        return false;
    }

    /**
     * A stimulus-named call made on an assertion, such as {@code verify(producer).send("orders", payload)}: its
     * arguments are what the test expects to be sent, not inputs.
     */
    static boolean verified(MethodCallExpr call) {
        Optional<Expression> scope = call.getScope();
        while (scope.isPresent() && scope.get() instanceof MethodCallExpr s) {
            if (isAssertionCall(s)) {
                return true;
            }
            scope = s.getScope();
        }
        return afterThen(call);
    }

    static void collectTokens(Node stmt, Map<String, String> constants, Set<String> tokens) {
        for (LiteralExpr lit : stmt.findAll(LiteralExpr.class)) {
            if (inStimulus(lit) || isDuration(lit)) {
                continue;
            }
            if (lit instanceof StringLiteralExpr s) {
                tokens.add(s.asString()); // the value, not its source: \" is a quote
            } else if (lit instanceof TextBlockLiteralExpr t) {
                tokens.add(t.getValue());
            } else if (lit.isBooleanLiteralExpr()) {
                tokens.add(String.valueOf(lit.asBooleanLiteralExpr().getValue())); // e.g. isEqualTo(true)
            } else if (lit.isCharLiteralExpr()) {
                tokens.add(String.valueOf(lit.asCharLiteralExpr().asChar())); // 'A' asserts A
            } else if (!lit.isNullLiteralExpr()) {
                String number = number(lit.toString());
                // -1 is a unary minus on 1: the expected value is -1, and isEqualTo(-1) must not satisfy a THEN of 1
                boolean negative = lit.getParentNode().orElse(null) instanceof UnaryExpr u
                        && u.getOperator() == UnaryExpr.Operator.MINUS;
                tokens.add(negative ? "-" + number : number);
            }
        }
        for (NameExpr n : stmt.findAll(NameExpr.class)) {
            if (!inStimulus(n) && !isDuration(n)) {
                addSymbol(n.getNameAsString(), constants, tokens);
            }
        }
        for (FieldAccessExpr f : stmt.findAll(FieldAccessExpr.class)) {
            if (!inStimulus(f)) {
                addSymbol(f.getNameAsString(), constants, tokens);
            }
        }
        for (ClassExpr c : stmt.findAll(ClassExpr.class)) {
            if (!inStimulus(c) && c.getType().isClassOrInterfaceType()) {
                tokens.add(c.getType().asClassOrInterfaceType().getNameAsString()); // isInstanceOf(XException.class)
            }
        }
        for (MethodCallExpr c : stmt.findAll(MethodCallExpr.class)) {
            String code = inStimulus(c) ? null : STATUS_MATCHERS.get(c.getNameAsString());
            if (code != null) {
                tokens.add(code);
            }
            String bool = inStimulus(c) ? null : BOOLEAN_MATCHERS.get(c.getNameAsString());
            if (bool != null) {
                tokens.add(bool); // isTrue() asserts the THEN value `true`
            }
        }
    }

    private static void addSymbol(String name, Map<String, String> constants, Set<String> tokens) {
        if (constants.containsKey(name)) {
            tokens.add(constants.get(name));
        }
        if (name.matches("[A-Z][A-Z0-9_]+")) {
            tokens.add(name);
            String code = STATUS_NAMES.get(name);
            if (code != null) {
                tokens.add(code);
            }
        }
    }

    /** static final fields with a literal initialiser, resolved by simple name. */
    /** The literal initializers of the class's {@code static final} fields, by name. */
    private static Map<String, Expression> constantLiterals(CompilationUnit cu) {
        Map<String, Expression> out = new HashMap<>();
        for (FieldDeclaration f : cu.findAll(FieldDeclaration.class)) {
            if (f.hasModifier(Modifier.Keyword.STATIC) && f.hasModifier(Modifier.Keyword.FINAL)) {
                for (VariableDeclarator v : f.getVariables()) {
                    v.getInitializer()
                            .filter(Expression::isLiteralExpr)
                            .ifPresent(init -> out.put(v.getNameAsString(), init));
                }
            }
        }
        return out;
    }

    /** A copy of the expression with each name of a class constant replaced by the constant's literal. */
    private static Expression withConstantValues(Expression e, Map<String, Expression> literals) {
        if (e instanceof NameExpr n && literals.containsKey(n.getNameAsString())) {
            return literals.get(n.getNameAsString()).clone();
        }
        Expression copy = e.clone();
        for (NameExpr n : copy.findAll(NameExpr.class)) {
            Expression literal = literals.get(n.getNameAsString());
            if (literal != null && n.getParentNode().isPresent()) {
                n.replace(literal.clone());
            }
        }
        // a longer wait or timeout is a normal repair (plan §5.3 item 3): the locked text does not hold its value
        for (LiteralExpr lit : copy.findAll(LiteralExpr.class)) {
            if (isDuration(lit)) {
                lit.replace(new NameExpr("duration"));
            }
        }
        return copy;
    }

    /** A numeric literal as its value: a type suffix goes (3L is 3, but in 0xFF the F is a digit), and 1_000 is 1000. */
    static String number(String raw) {
        return raw.replaceAll(raw.matches("0[xX].*") ? "[lL]$" : "[lLdDfF]$", "")
                .replace("_", "");
    }

    static Map<String, String> constants(CompilationUnit cu) {
        Map<String, String> out = new HashMap<>();
        for (FieldDeclaration f : cu.findAll(FieldDeclaration.class)) {
            if (!f.hasModifier(Modifier.Keyword.STATIC) || !f.hasModifier(Modifier.Keyword.FINAL)) {
                continue;
            }
            for (VariableDeclarator v : f.getVariables()) {
                v.getInitializer()
                        .filter(Expression::isLiteralExpr)
                        .ifPresent(init -> out.put(
                                v.getNameAsString(),
                                init.isStringLiteralExpr()
                                        ? init.asStringLiteralExpr().asString()
                                        : init.isCharLiteralExpr()
                                                ? String.valueOf(
                                                        init.asCharLiteralExpr().asChar())
                                                : init.isIntegerLiteralExpr()
                                                                || init.isLongLiteralExpr()
                                                                || init.isDoubleLiteralExpr()
                                                        ? number(init.toString())
                                                        : init.toString()));
            }
        }
        return out;
    }

    private static void hashResource(String value, Path testResources, StringBuilder watched) {
        String rel = value.startsWith("classpath:") ? value.substring(10) : value;
        if (testResources == null || !rel.matches("[\\w./-]+\\.(json|sql|ya?ml|xml|txt|csv|properties)")) {
            return;
        }
        Path file = testResources.resolve(rel.startsWith("/") ? rel.substring(1) : rel);
        if (Files.isRegularFile(file)) {
            watched.append(rel).append('=').append(Hashes.sha256(file));
        }
    }

    /** A comment is no assertion: rewording one changes neither the locked text nor the watched inputs. */
    private static final PrinterConfiguration NO_COMMENTS = new DefaultPrinterConfiguration()
            .removeOption(new DefaultConfigurationOption(DefaultPrinterConfiguration.ConfigOption.PRINT_COMMENTS));

    static String normalize(Object node) {
        String text = node instanceof Node n ? n.toString(NO_COMMENTS) : node.toString();
        return text.replaceAll("\\s+", "");
    }

    /** THEN literal check: every expected value of the spec must appear in an assertion (plan §5.3 item 2). */
    public static List<String> missingThenLiterals(List<String> thenLiterals, Set<String> tokens) {
        List<String> missing = new ArrayList<>();
        for (String lit : thenLiterals) {
            boolean ok = tokens.contains(lit)
                    || (lit.length() >= 3 && tokens.stream().anyMatch(t -> holds(t, lit)));
            if (!ok) {
                missing.add(lit);
            }
        }
        return missing;
    }

    /**
     * A longer value may hold the expected one (a message, a JSON body), but not as part of another number: -100,
     * 1000 and 100.5 do not assert 100; 100.00 does, and 12.50 asserts 12.5.
     */
    static boolean holds(String token, String lit) {
        String before = Character.isDigit(lit.charAt(0)) ? "(?<![0-9.-])" : "";
        // only zeros may follow: 100.00 holds 100 and 12.50 holds 12.5
        String after = !Character.isDigit(lit.charAt(lit.length() - 1))
                ? ""
                : lit.contains(".") ? "(?!0*[1-9])" : "(?![0-9]|\\.[0-9]*[1-9])";
        return Pattern.compile(before + Pattern.quote(lit) + after)
                .matcher(token)
                .find();
    }
}
