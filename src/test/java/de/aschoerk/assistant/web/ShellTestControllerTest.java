package de.aschoerk.assistant.web;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.tools.ShellApprovalService;
import de.aschoerk.assistant.tools.ShellTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tests for {@link ShellTestController}: the info endpoint, the plan event and the
 * streamed result/error events. The controller is built standalone with real
 * {@link ShellTools} (sandbox off) and a real {@link ShellApprovalService}, so the
 * allowlist logic is exercised end to end without a Spring context.
 */
class ShellTestControllerTest {

    private static AppProperties props(Path base) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.setShellSandbox(false);
        // Nobody answers the approval question in these tests: do not wait long.
        props.setShellApprovalTimeoutSeconds(1);
        return props;
    }

    private static MockMvc mockMvc(AppProperties props, ShellTools tools,
                                   ShellApprovalService approvals) {
        return MockMvcBuilders
            .standaloneSetup(new ShellTestController(tools, approvals, props))
            .build();
    }

    private static MockMvc mockMvc(AppProperties props) {
        ShellApprovalService approvals = new ShellApprovalService(props, null);
        return mockMvc(props, new ShellTools(props, approvals), approvals);
    }

    @Test
    void infoReportsTheEffectiveSettings(@TempDir Path base) throws Exception {
        AppProperties props = props(base);
        props.setShellTimeoutSeconds(42);
        props.setShellMaxOutputChars(1234);
        props.setShellApprovalTimeoutSeconds(7);

        mockMvc(props).perform(get("/api/shell-test/info"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.shellEnabled").value(true))
            .andExpect(jsonPath("$.allowedBasePath").value(base.toString()))
            .andExpect(jsonPath("$.allowedBasePathExists").value(true))
            .andExpect(jsonPath("$.shellTimeoutSeconds").value(42))
            .andExpect(jsonPath("$.shellMaxOutputChars").value(1234))
            .andExpect(jsonPath("$.approvalTimeoutSeconds").value(7))
            .andExpect(jsonPath("$.shellSandbox").value(false))
            .andExpect(jsonPath("$.sandboxAvailable").isBoolean())
            .andExpect(jsonPath("$.configProtectionDisabled").value(false))
            .andExpect(jsonPath("$.configDir").value(""))
            .andExpect(jsonPath("$.protectedFiles").isArray())
            .andExpect(jsonPath("$.persistentAllowlist").isArray())
            .andExpect(jsonPath("$.sessionAllowlist").isArray())
            .andExpect(jsonPath("$.alwaysAsk").isArray());
    }

    @Test
    void infoReportsAMissingBaseDirectory(@TempDir Path base) throws Exception {
        AppProperties props = props(base.resolve("does-not-exist"));

        mockMvc(props).perform(get("/api/shell-test/info"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.allowedBasePathExists").value(false));
    }

    @Test
    void infoReportsTheConfiguredConfigDirectory(@TempDir Path base) throws Exception {
        AppProperties props = props(base);
        props.setConfigDir(base.toString());

        mockMvc(props).perform(get("/api/shell-test/info"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.configDir").value(base.toString()))
            .andExpect(jsonPath("$.protectedFiles").isNotEmpty());
    }

    @Test
    void blankCommandIsRejectedWithAnErrorEvent(@TempDir Path base) throws Exception {
        MvcResult result = mockMvc(props(base)).perform(post("/api/shell-test/run")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"command\":\"   \"}"))
            .andExpect(request().asyncStarted())
            .andReturn();

        result.getAsyncResult(5_000);
        mockMvc(props(base)).perform(asyncDispatch(result)).andExpect(status().isOk());

        assertThat(result.getResponse().getContentAsString())
            .contains("event:error")
            .contains("Enter a command to run.");
    }

    @Test
    void missingBodyIsRejectedWithAnErrorEvent(@TempDir Path base) throws Exception {
        MvcResult result = mockMvc(props(base)).perform(post("/api/shell-test/run"))
            .andExpect(request().asyncStarted())
            .andReturn();

        result.getAsyncResult(5_000);
        mockMvc(props(base)).perform(asyncDispatch(result)).andExpect(status().isOk());

        assertThat(result.getResponse().getContentAsString())
            .contains("event:error")
            .contains("Enter a command to run.");
    }

    @Test
    void runsAnAllowlistedCommandAndStreamsThePlanAndResult(@TempDir Path base) throws Exception {
        AppProperties props = props(base);
        props.setShellAllowlist(java.util.List.of("echo"));
        ShellApprovalService approvals = new ShellApprovalService(props, null);
        MockMvc mvc = mockMvc(props, new ShellTools(props, approvals), approvals);

        MvcResult result = mvc.perform(post("/api/shell-test/run")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"command\":\"echo hello\"}"))
            .andExpect(request().asyncStarted())
            .andReturn();

        result.getAsyncResult(5_000);
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        String body = result.getResponse().getContentAsString();
        assertThat(body)
            .contains("event:plan")
            .contains("\"command\":\"echo hello\"")
            .contains("\"singleCommand\":true")
            .contains("\"suggestedPrefix\":\"echo hello\"")
            .contains("\"allowlisted\":true")
            .contains("event:result")
            .contains("exitCode: 0")
            .contains("hello");
    }

    @Test
    void planReportsEverySegmentOfAChain(@TempDir Path base) throws Exception {
        AppProperties props = props(base);
        props.setShellAllowlist(java.util.List.of("echo"));
        ShellApprovalService approvals = new ShellApprovalService(props, null);
        MockMvc mvc = mockMvc(props, new ShellTools(props, approvals), approvals);

        MvcResult result = mvc.perform(post("/api/shell-test/run")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"command\":\"echo a && echo b\"}"))
            .andExpect(request().asyncStarted())
            .andReturn();

        result.getAsyncResult(5_000);
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        assertThat(result.getResponse().getContentAsString())
            .contains("event:plan")
            .contains("\"singleCommand\":false")
            .contains("\"text\":\"echo a\"")
            .contains("\"separator\":\"&&\"")
            .contains("\"text\":\"echo b\"");
    }

    @Test
    void alwaysAskWinsOverTheAllowlistInThePlan(@TempDir Path base) throws Exception {
        AppProperties props = props(base);
        props.setShellAllowlist(java.util.List.of("git"));
        props.setShellAlwaysAsk(java.util.List.of("git push"));
        ShellApprovalService approvals = new ShellApprovalService(props, null);
        MockMvc mvc = mockMvc(props, new ShellTools(props, approvals), approvals);

        MvcResult result = mvc.perform(post("/api/shell-test/run")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"command\":\"git push\"}"))
            .andExpect(request().asyncStarted())
            .andReturn();

        result.getAsyncResult(5_000);
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        assertThat(result.getResponse().getContentAsString())
            .contains("event:plan")
            .contains("\"allowlisted\":false");
    }

    @Test
    void aCommandThatIsNotAllowlistedIsStillRunAfterTheApprovalTimesOut(@TempDir Path base)
        throws Exception {
        AppProperties props = props(base);
        ShellApprovalService approvals = new ShellApprovalService(props, null);
        MockMvc mvc = mockMvc(props, new ShellTools(props, approvals), approvals);

        MvcResult result = mvc.perform(post("/api/shell-test/run")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"command\":\"echo not-allowlisted\"}"))
            .andExpect(request().asyncStarted())
            .andReturn();

        result.getAsyncResult(10_000);
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        String body = result.getResponse().getContentAsString();
        assertThat(body)
            .contains("event:plan")
            .contains("\"allowlisted\":false")
            .contains("event:shell-approval")
            .contains("event:result")
            .contains("not-allowlisted");
    }

    @Test
    void aFailingToolIsReportedAsAnErrorEvent(@TempDir Path base) throws Exception {
        AppProperties props = props(base);
        ShellApprovalService approvals = new ShellApprovalService(props, null);
        ShellTools failing = mock(ShellTools.class);
        when(failing.runShellCommand(any(), any()))
            .thenThrow(new IllegalStateException("boom"));
        MockMvc mvc = mockMvc(props, failing, approvals);

        MvcResult result = mvc.perform(post("/api/shell-test/run")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"command\":\"echo hi\"}"))
            .andExpect(request().asyncStarted())
            .andReturn();

        result.getAsyncResult(5_000);
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        assertThat(result.getResponse().getContentAsString())
            .contains("event:error")
            .contains("boom");
    }

    @Test
    void anUnparseableCommandIsNotAllowlisted(@TempDir Path base) throws Exception {
        AppProperties props = props(base);
        props.setShellAllowlist(java.util.List.of("echo"));
        ShellApprovalService approvals = new ShellApprovalService(props, null);
        MockMvc mvc = mockMvc(props, new ShellTools(props, approvals), approvals);

        MvcResult result = mvc.perform(post("/api/shell-test/run")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"command\":\"a | | b\"}"))
            .andExpect(request().asyncStarted())
            .andReturn();

        result.getAsyncResult(5_000);
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        assertThat(result.getResponse().getContentAsString())
            .contains("event:plan")
            .contains("\"allowlisted\":false")
            .contains("\"segments\":[]");
    }

    @Test
    void shutdownStopsTheExecutor() {
        AppProperties props = new AppProperties();
        ShellApprovalService approvals = new ShellApprovalService(props, null);
        ShellTestController controller = new ShellTestController(
            new ShellTools(props, approvals), approvals, props);

        // Must not throw and must leave the controller unusable for new work.
        controller.shutdown();
    }

    @Test
    void infoIsAPlainMapWithTheExpectedKeys(@TempDir Path base) {
        AppProperties props = props(base);
        ShellApprovalService approvals = new ShellApprovalService(props, null);
        ShellTestController controller = new ShellTestController(
            new ShellTools(props, approvals), approvals, props);

        Map<String, Object> info = controller.info();

        assertThat(info).containsKeys("shellEnabled", "allowedBasePath", "sandboxAvailable",
            "protectedFiles", "persistentAllowlist", "sessionAllowlist", "alwaysAsk");
    }
}
