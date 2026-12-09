package de.aschoerk.assistant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link PrivilegeGuard}. The real uid of the test process is not root,
 * so the parsing logic is tested directly.
 */
class PrivilegeGuardTest {

    @Test
    void parsesAllFourUids() {
        assertThat(PrivilegeGuard.parseUids("Uid:\t1000\t1000\t1000\t1000"))
            .containsExactly(1000L, 1000L, 1000L, 1000L);
    }

    @Test
    void detectsRootInAnyPosition() {
        assertThat(PrivilegeGuard.parseUids("Uid:\t1000\t0\t1000\t1000"))
            .contains(0L);
        assertThat(PrivilegeGuard.parseUids("Uid:\t0\t0\t0\t0"))
            .contains(0L);
    }

    @Test
    void ignoresNonNumericTokens() {
        assertThat(PrivilegeGuard.parseUids("Uid:\t1000\t1000\t1000\t1000\t"))
            .containsExactly(1000L, 1000L, 1000L, 1000L);
    }

    @Test
    void returnsNullWhenNoUidsParse() {
        assertThat(PrivilegeGuard.parseUids("Uid:")).isNull();
        assertThat(PrivilegeGuard.parseUids("Uid:\tabc")).isNull();
    }

    @Test
    void currentProcessIsNotPrivileged() {
        // The test suite runs as a normal user; if this ever fails, the build itself is root.
        assertThat(PrivilegeGuard.isPrivileged()).isFalse();
    }

    @Test
    void parsesNoNewPrivsFlag() {
        assertThat(PrivilegeGuard.parseNoNewPrivs("NoNewPrivs:\t1")).isTrue();
        assertThat(PrivilegeGuard.parseNoNewPrivs("NoNewPrivs:\t0")).isFalse();
        assertThat(PrivilegeGuard.parseNoNewPrivs("NoNewPrivs:")).isFalse();
    }
}
