package de.aschoerk.assistant;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class AssistantApplication {
    public static void main(String[] args) {
        // Fail fast: never expose shell/file tools to a model while running as root.
        if (PrivilegeGuard.isPrivileged()) {
            System.err.println(PrivilegeGuard.refusalMessage());
            System.exit(1);
        }
        if (!PrivilegeGuard.noNewPrivilegesActive()) {
            System.err.println("""
                WARNING: PR_SET_NO_NEW_PRIVS is not active for this process.
                Shell commands are wrapped with 'setpriv --no-new-privs' when available, but
                starting the app with no-new-privs is stronger, e.g.:

                    setpriv --no-new-privs java -jar target/spring-local-ai-assistant-*.jar
                """);
        }
        SpringApplication.run(AssistantApplication.class, args);
    }
}
