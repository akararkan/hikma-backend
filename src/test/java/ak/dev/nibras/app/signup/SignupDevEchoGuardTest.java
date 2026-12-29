package ak.dev.nibras.app.signup;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SignupDevEchoGuardTest {

    static final String LOCAL = "jdbc:postgresql://localhost:5432/nibras";
    static final String REMOTE = "jdbc:postgresql://db.internal.example:5432/nibras";

    @Test
    void localDatabaseWithNoProfileOrAllowListedProfileIsAllowed() {
        assertTrue(DevEchoGuard.allowed(LOCAL, List.of()));
        assertTrue(DevEchoGuard.allowed(LOCAL, List.of("dev")));
        assertTrue(DevEchoGuard.allowed(LOCAL, List.of("local", "test")));
        assertTrue(DevEchoGuard.allowed("jdbc:postgresql://127.0.0.1/x", List.of("DEV")));
    }

    @Test
    void anyOtherProfileIsRefusedEvenOnALocalDatabase() {
        assertFalse(DevEchoGuard.allowed(LOCAL, List.of("prod")));
        assertFalse(DevEchoGuard.allowed(LOCAL, List.of("production")));
        assertFalse(DevEchoGuard.allowed(LOCAL, List.of("staging")));
        assertFalse(DevEchoGuard.allowed(LOCAL, List.of("dev", "eu-west")));
        assertFalse(DevEchoGuard.allowed(LOCAL, List.of("uat")));
    }

    @Test
    void aRemoteDatabaseIsRefusedWhateverTheProfile() {
        assertFalse(DevEchoGuard.allowed(REMOTE, List.of()));
        assertFalse(DevEchoGuard.allowed(REMOTE, List.of("dev")));
        assertFalse(DevEchoGuard.allowed("", List.of("dev")));
        assertFalse(DevEchoGuard.allowed(null, List.of()));
    }
}
