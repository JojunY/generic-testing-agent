package com.gta.core.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.gta.core.registry.CapabilityRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Code profiling (plan §6.1): entry points, flow ids, base package and capabilities of a service. */
class ProfilerTest {
    @TempDir
    Path root;

    private void source(String rel, String code) throws Exception {
        Path f = root.resolve("src/main/java").resolve(rel);
        Files.createDirectories(f.getParent());
        Files.writeString(f, code);
    }

    @BeforeEach
    void service() throws Exception {
        Files.writeString(root.resolve("pom.xml"), """
                <project>
                  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>4.1.0</version></parent>
                  <artifactId>order-service</artifactId>
                  <dependencies>
                    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-web</artifactId></dependency>
                    <dependency><groupId>org.springframework.kafka</groupId><artifactId>spring-kafka</artifactId></dependency>
                  </dependencies>
                </project>
                """);
        source("com/acme/order/OrderApplication.java", """
                package com.acme.order;
                @SpringBootApplication
                public class OrderApplication {}
                """);
        source("com/acme/order/api/OrderController.java", """
                package com.acme.order.api;
                @RestController
                @RequestMapping("/api/orders")
                public class OrderController {
                    @PostMapping
                    public Object create() { return null; }
                    @GetMapping({"/{id}", "/by-id/{id}"})
                    public Object find() { return null; }
                    public void helper() {}
                }
                """);
        source("com/acme/order/job/CleanupJob.java", """
                package com.acme.order.job;
                public class CleanupJob {
                    @Scheduled(cron = "0 0 * * * *")
                    public void run() {}
                }
                """);
        source("com/acme/order/messaging/PaymentListener.java", """
                package com.acme.order.messaging;
                public class PaymentListener {
                    @KafkaListener(topics = "payments")
                    public void onPayment(String event) {}
                }
                """);
    }

    private Map<String, ServiceProfile.EntryPoint> byFlowId(ServiceProfile p) {
        return p.entrypoints.stream().collect(Collectors.toMap(e -> e.flowId, e -> e));
    }

    @Test
    void shouldFindEveryKindOfEntryPoint() {
        ServiceProfile p = Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto");
        Map<String, ServiceProfile.EntryPoint> flows = byFlowId(p);

        assertEquals(
                List.of("order.create", "order.find", "cleanup.run", "payment.on-payment"),
                p.entrypoints.stream().map(e -> e.flowId).toList());
        ServiceProfile.EntryPoint create = flows.get("order.create");
        assertEquals("rest-api", create.capability);
        assertEquals("POST", create.httpMethod);
        assertEquals("/api/orders", create.path);
        assertEquals("method:com.acme.order.api.OrderController#create", create.ref);
        assertEquals("scheduler", flows.get("cleanup.run").capability);
        assertEquals("messaging", flows.get("payment.on-payment").capability);
    }

    @Test
    void shouldGiveAMethodNamedInChineseAValidFlowId() throws Exception {
        source("com/acme/order/api/RefundController.java", """
                package com.acme.order.api;
                @RestController
                public class RefundController {
                    @PostMapping("/refunds")
                    public Object 退款() { return null; }
                    @GetMapping("/refunds/{id}")
                    public Object 查询退款() { return null; }
                }
                """);

        List<String> refunds = Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto").entrypoints.stream()
                .map(e -> e.flowId)
                .filter(id -> id.startsWith("refund."))
                .toList();

        assertEquals(List.of("refund.http", "refund.http-2"), refunds);
        refunds.forEach(
                id -> assertTrue(com.gta.core.util.Ids.FLOW_ID.matcher(id).matches(), id));
    }

    @Test
    void shouldShortenAFlowNameThatRepeatsItsDomainUnlessItHasASpecOrTheNameIsTaken() {
        List<ServiceProfile.EntryPoint> entries = List.of(
                entry("borrow.book-borrow"),
                entry("borrow.cancel-borrow"),
                entry("borrow.return-borrow"),
                entry("borrow.return"));

        Profiler.dropRepeatedDomain(entries, flowId -> flowId.equals("borrow.cancel-borrow"));

        assertEquals(
                List.of("borrow.book", "borrow.cancel-borrow", "borrow.return-borrow", "borrow.return"),
                entries.stream().map(e -> e.flowId).toList(),
                "a flow with a spec keeps its name, and a short name already taken is not reused");
    }

    private static ServiceProfile.EntryPoint entry(String flowId) {
        ServiceProfile.EntryPoint e = new ServiceProfile.EntryPoint();
        e.flowId = flowId;
        return e;
    }

    @Test
    void shouldJoinTheClassAndMethodMappingsWithASlash() {
        assertEquals("/api/orders/{id}", Profiler.httpPath("/api/orders", "{id}"));
        assertEquals("/api/orders", Profiler.httpPath("/api/orders/", ""));
        assertEquals("/", Profiler.httpPath("", ""));
    }

    @Test
    void shouldTakeTheVerbOfARequestMappingFromItsMethodAttribute() throws Exception {
        source("com/acme/order/api/LegacyController.java", """
                package com.acme.order.api;
                @RestController
                @RequestMapping("/api/legacy")
                public class LegacyController {
                    @RequestMapping(value = "/{id}", method = RequestMethod.GET)
                    public Object get() { return null; }
                    @RequestMapping(method = {RequestMethod.POST})
                    public Object post() { return null; }
                    @RequestMapping(value = "/any", method = {RequestMethod.GET, RequestMethod.PUT})
                    public Object both() { return null; }
                }
                """);
        Map<String, ServiceProfile.EntryPoint> flows =
                byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"));

        assertEquals("GET", flows.get("legacy.get").httpMethod);
        assertEquals(2, flows.get("legacy.get").risk, "a read is lower risk than a write");
        assertEquals("POST", flows.get("legacy.post").httpMethod);
        assertEquals("ANY", flows.get("legacy.both").httpMethod, "several verbs are not one of them");
    }

    @Test
    void shouldKeepEveryPathOfAMapping() {
        ServiceProfile.EntryPoint find = byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"))
                .get("order.find");

        assertEquals("/api/orders/{id} | /api/orders/by-id/{id}", find.path);
        assertEquals(2, find.risk, "reads are lower risk than writes");
    }

    @Test
    void shouldTakeTheBasePackageFromTheApplicationClassOrTheConfiguration() {
        assertEquals("com.acme.order", Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto").basePackage);
        assertEquals("com.acme", Profiler.profile(root, CapabilityRegistry.loadBundled(), "com.acme").basePackage);
    }

    @Test
    void shouldFallBackToTheCommonPackageWithoutAnApplicationClass() throws Exception {
        Files.delete(root.resolve("src/main/java/com/acme/order/OrderApplication.java"));

        assertEquals("com.acme.order", Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto").basePackage);
    }

    @Test
    void shouldReadTheBuildFromThePom() {
        ServiceProfile p = Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto");

        assertEquals("order-service", p.artifactId);
        assertEquals(4, p.bootMajor);
        assertTrue(p.capabilities.contains("rest-api"), p.capabilities.toString());
        assertTrue(p.dependencies.contains("spring-kafka"));
    }

    @Test
    void shouldGiveFlowsOfTheSameNameDistinctIds() throws Exception {
        source("com/acme/order/api/v2/OrderController.java", """
                package com.acme.order.api.v2;
                @RestController
                public class OrderController {
                    @PostMapping("/v2/orders")
                    public Object create() { return null; }
                }
                """);

        List<String> ids = Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto").entrypoints.stream()
                .map(e -> e.flowId)
                .toList();

        assertTrue(ids.contains("order.create") && ids.contains("order.create-2"), ids.toString());
    }

    @Test
    void shouldProfileTheConfiguredModuleOfAMultiModuleRepository() throws Exception {
        Path repo = root.resolve("repo");
        Path module = repo.resolve("order-api");
        Files.createDirectories(module);
        Files.writeString(
                repo.resolve("pom.xml"),
                "<project><artifactId>orders</artifactId><modules><module>order-api</module></modules></project>");
        Files.move(root.resolve("pom.xml"), module.resolve("pom.xml"));
        Files.move(root.resolve("src"), module.resolve("src"));

        org.junit.jupiter.api.Assertions.assertThrows(
                com.gta.core.error.GtaException.class,
                () -> Profiler.profile(repo, CapabilityRegistry.loadBundled(), "auto"),
                "an aggregator without build.module must not read as a service with no flows");

        ServiceProfile p = Profiler.profile(
                new com.gta.core.config.GtaPaths(repo, "order-api"), CapabilityRegistry.loadBundled(), "auto");
        assertEquals("order-api", p.module);
        assertEquals("com.acme.order", p.basePackage);
        assertTrue(
                p.entrypoints.stream().anyMatch(e -> e.ref.contains("OrderController#create")),
                p.entrypoints.toString());
    }

    @Test
    void shouldFindRabbitAndSqsListenersAndQuartzJobs() throws Exception {
        source("com/acme/order/messaging/RefundListener.java", """
                package com.acme.order.messaging;
                public class RefundListener {
                    @RabbitListener(queues = "refunds")
                    public void onRefund(String event) {}
                    @SqsListener("returns")
                    public void onReturn(String event) {}
                }
                """);
        source("com/acme/order/job/ReportJob.java", """
                package com.acme.order.job;
                public class ReportJob extends QuartzJobBean {
                    protected void executeInternal(JobExecutionContext context) {}
                    void helper() {}
                }
                """);

        Map<String, ServiceProfile.EntryPoint> flows =
                byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"));

        assertEquals("messaging", flows.get("refund.on-refund").capability);
        assertEquals("messaging", flows.get("refund.on-return").capability);
        ServiceProfile.EntryPoint quartz = flows.get("report.execute-internal");
        assertEquals("scheduler", quartz.capability, flows.keySet().toString());
        assertTrue(quartz.trigger.contains("Quartz"), quartz.trigger);
        assertTrue(flows.keySet().stream().noneMatch(f -> f.endsWith(".helper")), "only the job method is a flow");
    }

    @Test
    void shouldDetectSecurityAndCachingAsCrossCuttingCapabilities() throws Exception {
        Files.writeString(
                root.resolve("pom.xml"),
                Files.readString(root.resolve("pom.xml"))
                        .replace(
                                "</dependencies>",
                                "<dependency><artifactId>spring-boot-starter-security</artifactId></dependency>"
                                        + "<dependency><artifactId>caffeine</artifactId></dependency></dependencies>"));

        ServiceProfile p = Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto");

        assertTrue(p.capabilities.containsAll(List.of("security", "caching")), p.capabilities.toString());
        assertTrue(
                p.entrypoints.stream()
                        .noneMatch(e -> "security".equals(e.capability) || "caching".equals(e.capability)),
                "cross-cutting capabilities add skills to flows, they are never flows themselves");
    }

    @Test
    void shouldNotTakeTheCiWorkflowsOfTheRepositoryForAWorkflowEngine() throws Exception {
        Files.createDirectories(root.resolve(".github/workflows"));
        Files.writeString(root.resolve(".github/workflows/gta-gate.yml"), "name: gta gate\n");

        ServiceProfile p = Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto");

        assertFalse(p.capabilities.contains("workflow"), p.capabilities.toString());
    }

    @Test
    void shouldFindSpringBatchJobBeans() throws Exception {
        source("com/acme/order/batch/ImportConfig.java", """
                package com.acme.order.batch;
                @Configuration
                public class ImportConfig {
                    @Bean
                    public Job importOrders(JobRepository jobs, Step load) { return null; }
                    @Bean
                    public Step load(JobRepository jobs) { return null; }
                }
                """);

        Map<String, ServiceProfile.EntryPoint> flows =
                byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"));

        assertEquals(
                "spring-batch",
                flows.get("import.orders").capability,
                flows.keySet().toString());
        assertTrue(
                flows.keySet().stream().noneMatch(f -> f.endsWith(".load")), "a Step is part of its job, not a flow");
    }

    @Test
    void shouldTurnEachMigrationIntoAFlow() throws Exception {
        Path migrations = root.resolve("src/main/resources/db/migration");
        Files.createDirectories(migrations);
        Files.writeString(migrations.resolve("V1__customers.sql"), "create table customer (id int);");
        Files.writeString(migrations.resolve("V2_1__Customer_Tier.sql"), "alter table customer add tier int;");
        Files.writeString(migrations.resolve("notes.txt"), "not a migration");
        Path changelog = root.resolve("src/main/resources/db/changelog");
        Files.createDirectories(changelog);
        Files.writeString(changelog.resolve("add-orders.yaml"), "databaseChangeLog: []");
        Files.writeString(changelog.resolve("001-init.yaml"), "databaseChangeLog: []");
        Files.writeString(migrations.resolve("V3__add_index.sql"), "create index a on customer (id);");
        Files.writeString(migrations.resolve("V7__add_index.sql"), "create index b on customer (tier);");

        Map<String, ServiceProfile.EntryPoint> flows =
                byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"));

        ServiceProfile.EntryPoint tier = flows.get("db.customer-tier");
        assertEquals("db-migration", tier.capability, flows.keySet().toString());
        assertEquals("file:src/main/resources/db/migration/V2_1__Customer_Tier.sql", tier.ref);
        assertEquals("Flyway V2_1", tier.trigger);
        assertEquals("db-migration", flows.get("db.add-orders").capability, "Liquibase changelogs too");
        assertTrue(flows.containsKey("db.customers"));
        assertTrue(flows.keySet().stream().noneMatch(f -> f.contains("notes")));
        assertTrue(flows.containsKey("db.migration-001-init"), "a flow name starts with a letter: " + flows.keySet());
        assertTrue(
                flows.containsKey("db.add-index") && flows.containsKey("db.add-index-2"), "each migration is a flow");
    }

    @Test
    void shouldNameEveryMigrationWithAValidFlowId() throws Exception {
        Path migrations = root.resolve("src/main/resources/db/migration");
        Files.createDirectories(migrations);
        Files.writeString(migrations.resolve("V1__2fa_secret.sql"), "alter table users add secret text;");
        // names with no letter or digit left, as a Chinese description gives (a migration named in Chinese)
        Files.writeString(migrations.resolve("V2__---.sql"), "create table a (id int);");
        Files.writeString(migrations.resolve("V3__+++.sql"), "create index i on a (id);");

        List<String> ids = Profiler.migrations(root.resolve("src/main/resources"), new java.util.HashSet<>()).stream()
                .map(e -> e.flowId)
                .toList();

        assertEquals(List.of("db.migration-2fa-secret", "db.migration", "db.migration-2"), ids);
        assertTrue(
                ids.stream()
                        .allMatch(
                                id -> com.gta.core.util.Ids.FLOW_ID.matcher(id).matches()),
                ids.toString());
    }

    @Test
    void shouldTellReactiveEndpointsAndGraphqlHandlersApart() throws Exception {
        source("com/acme/order/api/StockController.java", """
                package com.acme.order.api;
                @RestController
                @RequestMapping("/api/stock")
                public class StockController {
                    @PostMapping("/{id}/reserve")
                    public Mono<Stock> reserve() { return null; }
                    @GetMapping
                    public Flux<Stock> all() { return null; }
                }
                """);
        source("com/acme/order/graphql/OrderGraphqlController.java", """
                package com.acme.order.graphql;
                @Controller
                public class OrderGraphqlController {
                    @QueryMapping
                    public Order order(String id) { return null; }
                    @MutationMapping
                    public Order cancel(String id) { return null; }
                }
                """);

        Map<String, ServiceProfile.EntryPoint> flows =
                byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"));

        assertEquals("webflux", flows.get("stock.reserve").capability, "a Mono handler is reactive");
        assertEquals("webflux", flows.get("stock.all").capability);
        assertEquals("rest-api", flows.get("order.create").capability, "a plain handler stays rest-api");
        assertEquals(
                "graphql-api",
                flows.get("order-graphql.order").capability,
                flows.keySet().toString());
        assertEquals("GraphQL mutation cancel", flows.get("order-graphql.cancel").trigger);
        assertEquals(6, flows.get("order-graphql.cancel").risk, "a mutation is riskier than a query");
    }

    @Test
    void shouldTurnStompHandlersWebSocketHandlersAndEventStreamsIntoWebsocketFlows() throws Exception {
        source("com/acme/order/ws/PriceController.java", """
                package com.acme.order.ws;
                @Controller
                @MessageMapping("/prices")
                public class PriceController {
                    @MessageMapping("/update")
                    @SendTo("/topic/prices")
                    public PriceUpdate update(PriceUpdate update) { return update; }
                    @SubscribeMapping("/latest")
                    public PriceUpdate latest() { return null; }
                    public void helper() {}
                }
                """);
        source("com/acme/order/ws/PriceStreamController.java", """
                package com.acme.order.ws;
                @RestController
                @RequestMapping("/api/prices")
                public class PriceStreamController {
                    @GetMapping("/ticks")
                    public SseEmitter ticks() { return null; }
                    @GetMapping("/live")
                    public Flux<ServerSentEvent<Price>> live() { return null; }
                    @GetMapping(path = "/feed", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
                    public Flux<Price> feed() { return null; }
                    @GetMapping("/all")
                    public Flux<Price> all() { return null; }
                    @GetMapping("/wrapped")
                    public ResponseEntity<SseEmitter> wrapped() { return null; }
                    @GetMapping(path = "/braced", produces = {MediaType.TEXT_EVENT_STREAM_VALUE})
                    public Flux<Price> braced() { return null; }
                    @GetMapping(path = "/either", produces = {MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_EVENT_STREAM_VALUE})
                    public List<Price> either() { return null; }
                }
                """);
        source("com/acme/order/ws/EchoHandler.java", """
                package com.acme.order.ws;
                public class EchoHandler extends TextWebSocketHandler {
                    @Override
                    protected void handleTextMessage(WebSocketSession session, TextMessage message) {}
                    private void log() {}
                }
                """);

        Map<String, ServiceProfile.EntryPoint> flows =
                byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"));

        ServiceProfile.EntryPoint update = flows.get("price.update");
        assertEquals("websocket", update.capability, flows.keySet().toString());
        assertEquals("STOMP send /prices/update", update.trigger, "the class prefix comes first");
        assertEquals(6, update.risk);
        assertEquals("STOMP subscribe /prices/latest", flows.get("price.latest").trigger);
        assertEquals(3, flows.get("price.latest").risk, "a subscription only reads");
        assertTrue(!flows.containsKey("price.helper"), "a method without a mapping is no flow");
        assertEquals("websocket", flows.get("price-stream.ticks").capability, "SseEmitter is a stream");
        assertEquals("websocket", flows.get("price-stream.live").capability, "Flux<ServerSentEvent> too");
        assertEquals("websocket", flows.get("price-stream.feed").capability, "and produces text/event-stream");
        assertEquals("websocket", flows.get("price-stream.braced").capability, "one media type in braces too");
        assertEquals("webflux", flows.get("price-stream.all").capability, "a plain Flux stays webflux");
        assertEquals("websocket", flows.get("price-stream.wrapped").capability, "ResponseEntity<SseEmitter> too");
        assertEquals("rest-api", flows.get("price-stream.either").capability, "JSON or a stream: not only a stream");
        assertEquals(
                "websocket",
                flows.values().stream()
                        .filter(e -> "WebSocket EchoHandler".equals(e.trigger))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError(flows.keySet().toString()))
                        .capability);
    }

    @Test
    void shouldTurnEachRpcOfAGrpcServiceIntoAFlow() throws Exception {
        source("com/acme/order/grpc/StockGrpcService.java", """
                package com.acme.order.grpc;
                @Service
                public class StockGrpcService extends StockServiceGrpc.StockServiceImplBase {
                    @Override
                    public void getStock(StockRequest request, StreamObserver<StockReply> reply) {}
                    private void helper(StreamObserver<StockReply> reply) {}
                }
                """);

        Map<String, ServiceProfile.EntryPoint> flows =
                byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"));

        ServiceProfile.EntryPoint rpc = flows.get("stock.get");
        assertEquals("grpc-api", rpc.capability, flows.keySet().toString());
        assertEquals("gRPC StockService.getStock", rpc.trigger);
        assertTrue(flows.keySet().stream().noneMatch(f -> f.endsWith(".helper")), "only overridden RPCs are flows");
    }

    @Test
    void shouldTurnTemporalWorkflowsStateMachinesAndBpmnProcessesIntoFlows() throws Exception {
        source("com/acme/order/flow/RestockWorkflow.java", """
                package com.acme.order.flow;
                @WorkflowInterface
                public interface RestockWorkflow {
                    @WorkflowMethod
                    String restock(String productId, int quantity);
                    @SignalMethod
                    void pause();
                }
                """);
        source("com/acme/order/flow/RestockWorkflowImpl.java", """
                package com.acme.order.flow;
                public class RestockWorkflowImpl implements RestockWorkflow {
                    public String restock(String productId, int quantity) { return "restocked"; }
                    public void pause() {}
                }
                """);
        source("com/acme/order/flow/OrderStateMachineConfig.java", """
                package com.acme.order.flow;
                @Configuration
                @EnableStateMachine
                public class OrderStateMachineConfig extends EnumStateMachineConfigurerAdapter<States, Events> {
                    @Override
                    public void configure(StateMachineStateConfigurer<States, Events> states) {}
                    @Override
                    public void configure(StateMachineTransitionConfigurer<States, Events> transitions) {}
                }
                """);
        Path bpmn = root.resolve("src/main/resources/processes");
        Files.createDirectories(bpmn);
        Files.writeString(bpmn.resolve("Order_Approval.bpmn"), "<definitions/>");

        Map<String, ServiceProfile.EntryPoint> flows =
                byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"));

        ServiceProfile.EntryPoint temporal = flows.get("restock.restock");
        assertEquals("workflow", temporal.capability, flows.keySet().toString());
        assertEquals("method:com.acme.order.flow.RestockWorkflowImpl#restock", temporal.ref, "the implementation");
        assertTrue(!flows.containsKey("restock.pause"), "a signal is part of the workflow, not a flow of its own");
        ServiceProfile.EntryPoint machine = flows.get("order.transitions");
        assertEquals("workflow", machine.capability, flows.keySet().toString());
        assertEquals("Spring Statemachine OrderStateMachineConfig", machine.trigger);
        ServiceProfile.EntryPoint process = flows.get("process.order-approval");
        assertEquals(
                "file:src/main/resources/processes/Order_Approval.bpmn",
                process.ref,
                flows.keySet().toString());
        assertEquals("workflow", process.capability);
    }

    @Test
    void shouldTurnEachCompositeBeamTransformIntoAFlow() throws Exception {
        source("com/acme/order/report/LowStockTransform.java", """
                package com.acme.order.report;
                public class LowStockTransform extends PTransform<PCollection<KV<String, Integer>>, PCollection<String>> {
                    @Override
                    public PCollection<String> expand(PCollection<KV<String, Integer>> stock) { return null; }
                    static boolean low(int stock) { return stock < 3; }
                }
                """);

        Map<String, ServiceProfile.EntryPoint> flows =
                byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"));

        ServiceProfile.EntryPoint transform = flows.get("low-stock.transform");
        assertEquals("beam-pipeline", transform.capability, flows.keySet().toString());
        assertEquals("method:com.acme.order.report.LowStockTransform#expand", transform.ref);
        assertTrue(flows.keySet().stream().noneMatch(f -> f.endsWith(".low")), "helpers are not flows");
    }

    private void dependency(String artifactId) throws Exception {
        Files.writeString(
                root.resolve("pom.xml"),
                Files.readString(root.resolve("pom.xml"))
                        .replace(
                                "</dependencies>",
                                "<dependency><artifactId>" + artifactId + "</artifactId></dependency></dependencies>"));
    }

    private void functionBeans() throws Exception {
        source("com/acme/order/stream/RecallFunctions.java", """
                package com.acme.order.stream;
                @Configuration
                public class RecallFunctions {
                    @Bean
                    public Function<RecallNotice, ReturnInstruction> recall() { return null; }
                    @Bean
                    public Consumer<BorrowBooked> audit() { return null; }
                    @Bean
                    public Supplier<Heartbeat> heartbeat() { return null; }
                    @Bean
                    public Clock clock() { return null; }
                }
                """);
    }

    @Test
    void shouldTurnFunctionBeansIntoFlowsOnlyInAServiceThatBindsThem() throws Exception {
        functionBeans();

        Map<String, ServiceProfile.EntryPoint> plain =
                byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"));
        assertTrue(
                plain.values().stream().noneMatch(e -> "function".equals(e.kind)),
                "a @Bean Function is a helper bean without Spring Cloud Function or Stream");

        dependency("spring-cloud-function-adapter-gcp");
        ServiceProfile functions = Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto");
        ServiceProfile.EntryPoint recall = byFlowId(functions).get("recall.recall");
        assertEquals(
                "cloud-function",
                recall.capability,
                byFlowId(functions).keySet().toString());
        assertEquals("Spring Cloud Function recall", recall.trigger);
        assertTrue(functions.capabilities.contains("cloud-function"));

        dependency("spring-cloud-stream-binder-kafka");
        Map<String, ServiceProfile.EntryPoint> stream =
                byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"));
        assertEquals("messaging", stream.get("recall.recall").capability, "Cloud Stream binds the functions");
        assertEquals("Spring Cloud Stream recall-in-0 -> recall-out-0", stream.get("recall.recall").trigger);
        assertEquals("Spring Cloud Stream audit-in-0", stream.get("recall.audit").trigger);
        assertEquals("Spring Cloud Stream heartbeat-out-0", stream.get("recall.heartbeat").trigger);
        assertTrue(stream.keySet().stream().noneMatch(f -> f.endsWith(".clock")), "other beans are not flows");

        source("com/acme/order/stream/PricingFunctions.java", """
                package com.acme.order.stream;
                public class PricingFunctions {
                    @Scheduled(cron = "0 0 * * * *")
                    public void refresh() {}
                }
                """);
        assertTrue(
                byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"))
                        .containsKey("pricing-functions.refresh"),
                "only function beans drop the Functions suffix: other flows keep their names");
    }

    @Test
    void shouldTurnEachIntegrationFlowBeanIntoAFlow() throws Exception {
        dependency("spring-boot-starter-integration");
        source("com/acme/order/integration/FeeAccrualIntegrationConfig.java", """
                package com.acme.order.integration;
                @Configuration
                public class FeeAccrualIntegrationConfig {
                    @Bean
                    public IntegrationFlow feeAccrualFlow() { return null; }
                    @Bean
                    public IntegrationFlow recallNoticeFlow() { return null; }
                    @Bean
                    public MessageChannel accruals() { return null; }
                }
                """);

        ServiceProfile p = Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto");
        Map<String, ServiceProfile.EntryPoint> flows = byFlowId(p);

        ServiceProfile.EntryPoint accrual = flows.get("fee-accrual.flow");
        assertEquals("integration", accrual.capability, flows.keySet().toString());
        assertEquals("Spring Integration flow feeAccrualFlow", accrual.trigger);
        assertEquals("method:com.acme.order.integration.FeeAccrualIntegrationConfig#feeAccrualFlow", accrual.ref);
        assertEquals("integration", flows.get("fee-accrual.recall-notice").capability);
        assertTrue(flows.keySet().stream().noneMatch(f -> f.endsWith(".accruals")), "channels are not flows");
        assertTrue(p.capabilities.contains("integration"));
    }

    @Test
    void shouldKeepAHolderFlowOutOfTheReservedFoundationDomain() throws Exception {
        dependency("spring-boot-starter-integration");
        source("com/acme/order/integration/FoundationIntegrationConfig.java", """
                package com.acme.order.integration;
                @Configuration
                public class FoundationIntegrationConfig {
                    @Bean
                    public IntegrationFlow feeFlow() { return null; }
                }
                """);

        Map<String, ServiceProfile.EntryPoint> flows =
                byFlowId(Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto"));

        assertTrue(flows.containsKey("foundation-integration.fee"), "the class's own domain: " + flows.keySet());
        assertTrue(flows.keySet().stream().noneMatch(f -> f.startsWith("foundation.")), "foundation is reserved");
    }

    @Test
    void shouldTellAMigrationFlowApartFromACodeFlowOfTheSameName() throws Exception {
        source("com/acme/order/api/DbController.java", """
                package com.acme.order.api;
                @RestController
                public class DbController {
                    @PostMapping("/db/index")
                    public void addIndex() {}
                }
                """);
        Path migrations = root.resolve("src/main/resources/db/migration");
        Files.createDirectories(migrations);
        Files.writeString(migrations.resolve("V3__add_index.sql"), "create index i on a (id);");

        ServiceProfile p = Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto");
        List<String> ids = p.entrypoints.stream().map(e -> e.flowId).toList();

        assertEquals(ids.size(), new java.util.HashSet<>(ids).size(), "every flow has its own id: " + ids);
        assertTrue(ids.containsAll(List.of("db.add-index", "db.add-index-2")), ids.toString());
    }

    @Test
    void shouldDetectResilienceAndSecretManagerAsCrossCuttingCapabilities() throws Exception {
        dependency("resilience4j-spring-boot3");
        dependency("spring-cloud-gcp-starter-secretmanager");

        ServiceProfile p = Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto");

        assertTrue(p.capabilities.containsAll(List.of("resilience", "secret-manager")), p.capabilities.toString());
        assertTrue(p.entrypoints.stream()
                .noneMatch(e -> "resilience".equals(e.capability) || "secret-manager".equals(e.capability)));
    }

    @Test
    void shouldFindTheCucumberSuiteWithItsFeaturesAndGlue() throws Exception {
        Path suite = root.resolve("src/test/java/com/acme/order/RunCucumberTest.java");
        Files.createDirectories(suite.getParent());
        Files.writeString(suite, """
                package com.acme.order;
                @Suite
                @IncludeEngines("cucumber")
                @SelectClasspathResource("acceptance/")
                @ConfigurationParameter(key = GLUE_PROPERTY_NAME, value = "com.acme.order.steps")
                public class RunCucumberTest {}
                """);

        ServiceProfile.Cucumber c = Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto").cucumber;

        assertEquals("com.acme.order.RunCucumberTest", c.suite);
        assertEquals("acceptance", c.features);
        assertEquals("com.acme.order.steps", c.glue);

        Files.writeString(suite, """
                package com.acme.order;
                @Suite
                @IncludeEngines("cucumber")
                public class RunCucumberTest {}
                """);
        Files.createDirectories(root.resolve("src/test/resources"));
        Files.writeString(
                root.resolve("src/test/resources/junit-platform.properties"), "cucumber.glue=com.acme.glue\n");
        c = Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto").cucumber;
        assertEquals("com/acme/order", c.features, "the suite's package by default");
        assertEquals("com.acme.glue", c.glue);

        Files.delete(suite);
        assertEquals(
                null, Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto").cucumber, "JUnit tests then");
    }

    @Test
    void shouldProfileARootProjectWithSourcesOfItsOwnAndAnIncludedModule() throws Exception {
        Files.writeString(
                root.resolve("pom.xml"),
                Files.readString(root.resolve("pom.xml"))
                        .replace("</project>", "<modules><module>api-client</module></modules></project>"));

        ServiceProfile p = Profiler.profile(root, CapabilityRegistry.loadBundled(), "auto");

        assertEquals("com.acme.order", p.basePackage);
    }
}
