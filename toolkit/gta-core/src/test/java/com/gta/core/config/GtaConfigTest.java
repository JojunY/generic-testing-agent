package com.gta.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.gta.core.error.ErrorCode;
import com.gta.core.error.GtaException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GtaConfigTest {
    @TempDir
    Path root;

    private GtaConfig load(String json) throws Exception {
        GtaPaths paths = new GtaPaths(root);
        Files.createDirectories(paths.gta());
        Files.writeString(paths.config(), json);
        return GtaConfig.load(paths);
    }

    @Test
    void shouldReportAMistypedKeyInsteadOfIgnoringIt() {
        GtaException e = assertThrows(GtaException.class, () -> load("{ \"budgets\": { \"maxItemPerSession\": 3 } }"));

        assertEquals(ErrorCode.CONFIG_INVALID, e.code());
        assertTrue(e.getMessage().contains("maxItemPerSession"), e.getMessage());
    }

    @Test
    void shouldAcceptTheSchemaReference() throws Exception {
        GtaConfig c = load(
                "{ \"$schema\": \"./schemas/config.v1.schema.json\", \"budgets\": { \"maxItemsPerSession\": 3 } }");

        assertEquals(3, c.budgets.maxItemsPerSession);
    }

    @Test
    void shouldKeepTheDefaultForANullValue() throws Exception {
        GtaConfig c = load("{ \"output\": { \"language\": null }, \"build\": null, "
                + "\"budgets\": { \"maxItemsPerSession\": null } }");

        assertEquals("en", c.output.language, "null is the same as a missing key");
        assertEquals("auto", c.build.tool);
        assertEquals(5, c.budgets.maxItemsPerSession);
    }

    @Test
    void shouldNotLetARepositoryLowerTheOrganisationFloors() throws Exception {
        GtaConfig c = load(
                "{ \"qualityGates\": { \"oracleReview\": false, \"stabilityRepeat\": 1 }, \"spec\": { \"maxQuestionsPerRound\": 9 } }");

        assertTrue(c.qualityGates.oracleReview);
        assertEquals(2, c.qualityGates.stabilityRepeat);
        assertEquals(5, c.spec.maxQuestionsPerRound);
    }

    @Test
    void shouldNeedAtLeastOneFailureBeforePausingTheRun() throws Exception {
        GtaConfig c = load("{ \"budgets\": { \"maxConsecutiveFailures\": 0 } }");

        assertEquals(1, c.budgets.maxConsecutiveFailures, "the schema's minimum: 0 would pause every run");
    }

    @Test
    void shouldKeepTheTimeoutsAtLeastOneMinute() throws Exception {
        GtaConfig c = load("{ \"budgets\": { \"nodeTimeoutMinutes\": 0, \"sessionIdleMinutes\": -5 } }");

        assertEquals(1, c.budgets.nodeTimeoutMinutes, "0 would kill every test run at once");
        assertEquals(1, c.budgets.sessionIdleMinutes, "0 would make every session stale at once");
    }

    @Test
    void shouldRefuseWhatTheConfigSchemaRefuses() {
        for (String json : java.util.List.of(
                "{ \"schemaVersion\": \"2.0\" }",
                "{ \"qualityGates\": { \"concernsCharacterizationRatio\": 1.5 } }",
                "{ \"qualityGates\": { \"mutation\": { \"minStrength\": -0.1 } } }",
                "{ \"environments\": { \"oracle\": { \"testUrl\": \"jdbc:postgresql://db/test\" } } }")) {
            assertEquals(
                    ErrorCode.CONFIG_INVALID,
                    assertThrows(GtaException.class, () -> load(json)).code(),
                    json);
        }
    }

    @Test
    void shouldReadTheSpecSourceAndRefuseAnUnknownOne() throws Exception {
        assertEquals("gta", load("{}").spec.source);
        assertEquals("openspec", load("{ \"spec\": { \"source\": \"openspec\" } }").spec.source);

        GtaException e = assertThrows(GtaException.class, () -> load("{ \"spec\": { \"source\": \"jira\" } }"));
        assertEquals(ErrorCode.CONFIG_INVALID, e.code());
    }

    @Test
    void shouldReadTheBuildToolAndRefuseAnUnknownOne() throws Exception {
        assertEquals("auto", load("{}").build.tool, "auto: Gradle when the service has a Gradle build and no pom.xml");
        assertEquals("gradle", load("{ \"build\": { \"tool\": \"gradle\" } }").build.tool);

        GtaException e = assertThrows(GtaException.class, () -> load("{ \"build\": { \"tool\": \"ant\" } }"));
        assertEquals(ErrorCode.CONFIG_INVALID, e.code());
    }

    @Test
    void shouldReadTheCucumberSettingAndRefuseAnUnknownOne() throws Exception {
        assertEquals("auto", load("{}").build.cucumber);
        assertEquals("off", load("{ \"build\": { \"cucumber\": \"off\" } }").build.cucumber);

        GtaException e = assertThrows(GtaException.class, () -> load("{ \"build\": { \"cucumber\": \"OFF\" } }"));
        assertEquals(ErrorCode.CONFIG_INVALID, e.code(), "a typo must not silently keep the Cucumber suite");
    }
}
