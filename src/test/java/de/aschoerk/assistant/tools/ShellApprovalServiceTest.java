package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.service.ChatEventListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ShellApprovalService}: the allowlists, the approval question and
 * the fallback when nobody answers.
 */
class ShellApprovalServiceTest {

    private static AppProperties props() {
        AppProperties props = new AppProperties();
        props.setShellApprovalTimeoutSeconds(5);
        return props;
    }

    /** A listener that records events and answers the question from another thread. */
    private static final class AnsweringListener implements ChatEventListener {
        final List<Map<String, Object>> events = new ArrayList<>();
        private final String decision;
        private final ShellApprovalService service;

        AnsweringListener(ShellApprovalService service, String decision) {
            this.service = service;
            this.decision = decision;
        }

        @Override
        public void onEvent(String type, Map<String, Object> data) {
            events.add(data);
            if ("shell-approval".equals(type)) {
                CompletableFuture.runAsync(() -> service.answer((String) data.get("id"), decision));
            }
        }

        @Override
        public boolean interactive() {
            return true;
        }
    }

    @Test
    void runsWithTheNormalTimeoutWhenNobodyCanAnswer() {
        ShellApprovalService service = new ShellApprovalService(props(), null);

        assertThat(service.requestApproval("mvn test", null))
            .isEqualTo(ShellApprovalService.Decision.TIMEOUT);
        assertThat(service.requestApproval("mvn test", ChatEventListener.NOOP))
            .isEqualTo(ShellApprovalService.Decision.TIMEOUT);
    }

    @Test
    void asksTheUserAndHonoursAllowOnce() {
        ShellApprovalService service = new ShellApprovalService(props(), null);
        AnsweringListener listener = new AnsweringListener(service, "ALLOW_ONCE");

        assertThat(service.requestApproval("mvn test", listener))
            .isEqualTo(ShellApprovalService.Decision.ALLOW_ONCE);
        assertThat(listener.events).hasSize(1);
        assertThat(listener.events.get(0)).containsEntry("command", "mvn test")
            .containsEntry("prefix", "mvn test");
        // ALLOW_ONCE is not remembered.
        assertThat(service.sessionAllowlist()).isEmpty();
        assertThat(service.requestApproval("mvn test", null))
            .isEqualTo(ShellApprovalService.Decision.TIMEOUT);
    }

    @Test
    void remembersThePrefixForTheSession() {
        ShellApprovalService service = new ShellApprovalService(props(), null);
        AnsweringListener listener = new AnsweringListener(service, "ALLOW_SESSION");

        assertThat(service.requestApproval("mvn test -DskipTests", listener))
            .isEqualTo(ShellApprovalService.Decision.ALLOW_SESSION);
        assertThat(service.sessionAllowlist()).containsExactly("mvn test");
        // The next matching command is allowed without asking, even without a listener.
        assertThat(service.requestApproval("mvn test -o", null))
            .isEqualTo(ShellApprovalService.Decision.ALLOW_SESSION);
        // A different command still asks.
        assertThat(service.requestApproval("git status", null))
            .isEqualTo(ShellApprovalService.Decision.TIMEOUT);
    }

    @Test
    void deniesWhenTheUserSaysNo() {
        ShellApprovalService service = new ShellApprovalService(props(), null);
        AnsweringListener listener = new AnsweringListener(service, "DENY");

        assertThat(service.requestApproval("rm -rf build", listener))
            .isEqualTo(ShellApprovalService.Decision.DENY);
        assertThat(service.sessionAllowlist()).isEmpty();
    }

    @Test
    void persistentAllowlistIsMatchedWithoutAsking() {
        AppProperties props = props();
        props.setShellAllowlist(List.of("git status"));
        ShellApprovalService service = new ShellApprovalService(props, null);

        assertThat(service.requestApproval("git status --short", null))
            .isEqualTo(ShellApprovalService.Decision.ALLOW_FOREVER);
    }

    @Test
    void neverAllowlistsChainedCommands() {
        ShellApprovalService service = new ShellApprovalService(props(), null);
        AnsweringListener listener = new AnsweringListener(service, "ALLOW_SESSION");

        assertThat(service.requestApproval("mvn test; rm -rf /", listener))
            .isEqualTo(ShellApprovalService.Decision.TIMEOUT);
        assertThat(listener.events).isEmpty();
        assertThat(service.sessionAllowlist()).isEmpty();
    }

    @Test
    void timesOutWhenTheQuestionIsNotAnswered() {
        AppProperties props = props();
        props.setShellApprovalTimeoutSeconds(1);
        ShellApprovalService service = new ShellApprovalService(props, null);
        // Interactive, but the user never clicks anything.
        ChatEventListener silent = new ChatEventListener() {
            @Override
            public void onEvent(String type, Map<String, Object> data) {
            }

            @Override
            public boolean interactive() {
                return true;
            }
        };

        long start = System.nanoTime();
        assertThat(service.requestApproval("mvn test", silent))
            .isEqualTo(ShellApprovalService.Decision.TIMEOUT);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isGreaterThanOrEqualTo(900);
        assertThat(service.pending()).isEmpty();
    }

    @Test
    void answersOnlyKnownApprovals() {
        ShellApprovalService service = new ShellApprovalService(props(), null);

        assertThat(service.answer("unknown", "ALLOW_ONCE")).isFalse();
        assertThat(service.answer(null, "ALLOW_ONCE")).isFalse();
        assertThat(service.answer("unknown", "NONSENSE")).isFalse();
    }

    @Test
    void sessionAllowlistCanBeEditedDirectly() {
        ShellApprovalService service = new ShellApprovalService(props(), null);

        assertThat(service.allowForSession("mvn test")).isEqualTo("mvn test");
        assertThat(service.allowForSession("a && b")).isNull();
        assertThat(service.sessionAllowlist()).containsExactly("mvn test");
        assertThat(service.revokeSession("mvn test")).isTrue();
        assertThat(service.sessionAllowlist()).isEmpty();
    }

    @Test
    void shellToolsRunUnboundedWhenThePrefixIsAllowlisted(@TempDir Path base) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.setShellSandbox(false);
        props.setShellAllowlist(List.of("echo"));

        String out = new ShellTools(props, new ShellApprovalService(props, null))
            .runShellCommand("echo hi", null);

        assertThat(out).contains("exitCode: 0 (no timeout)").contains("stdout:\nhi");
    }

    @Test
    void shellToolsRefuseWhenTheUserDenies(@TempDir Path base) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.setShellSandbox(false);
        ShellApprovalService service = new ShellApprovalService(props, null);
        AnsweringListener listener = new AnsweringListener(service, "DENY");

        String out = ToolInvocationContext.withListener(listener,
            () -> new ShellTools(props, service).runShellCommand("echo hi", null));

        assertThat(out).startsWith("Refused: the user did not allow this command to run.");
    }
}
