package ak.dev.nibras.app.signup.contacts;

import ak.dev.nibras.app.common.exception.AppException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** A legacy e-mail account made after change set 038 has no birth date, so its age is unknown: no contact discovery, no sync. */
class ContactAgeUnknownTest {

    static final Instant SINCE = Instant.parse("2026-12-29T00:00:00Z");
    final UUID me = new UUID(0, 9);
    final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    final ContactService svc = new ContactService(jdbc, null, null, null, new SimpleMeterRegistry(), "pepper");

    void evidence(boolean noBirth, Instant createdAt) {
        when(jdbc.queryForList(eq(ContactService.AGE_EVIDENCE), anyMap()))
                .thenReturn(List.of(Map.of("no_birth", noBirth, "created_at", Timestamp.from(createdAt))));
    }

    @Test
    void ruleCoversOnlyNoBirthDateCreatedOnOrAfterTheCutoff() {
        assertThat(ContactService.ageUnknown(true, Timestamp.from(SINCE.plusSeconds(1)), SINCE)).isTrue();
        assertThat(ContactService.ageUnknown(true, Timestamp.from(SINCE), SINCE)).isTrue();
        assertThat(ContactService.ageUnknown(true, Timestamp.from(SINCE.minusSeconds(1)), SINCE)).isFalse();   // before 038: legacy adult
        assertThat(ContactService.ageUnknown(false, Timestamp.from(SINCE.plusSeconds(1)), SINCE)).isFalse();   // has a birth date
        assertThat(ContactService.ageUnknown(true, null, SINCE)).isTrue();                                       // unreadable: fail closed
    }

    @Test
    void theCutoffComesFromAPropertyWithADocumentedDefault() {
        assertThat(ContactService.parseSince(null)).isEqualTo(SINCE);
        assertThat(ContactService.parseSince("garbage")).isEqualTo(SINCE);
        assertThat(ContactService.parseSince("2027-01-05T00:00:00Z")).isEqualTo(Instant.parse("2027-01-05T00:00:00Z"));
    }

    @Test
    void consentRefusesDiscoverabilityAndSyncButAllowsEverythingOff() {
        evidence(true, SINCE.plusSeconds(3600));
        when(jdbc.queryForList(anyString(), any(SqlParameterSource.class))).thenReturn(List.of(Map.of("id", me)));
        for (String disc : new String[]{"everyone", "mutual"}) {
            assertThatThrownBy(() -> svc.consent(me, false, false, disc))
                    .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("CONTACTS_MINOR"));
        }
        assertThatThrownBy(() -> svc.consent(me, true, false, "nobody")).isInstanceOf(AppException.class);
        assertThatThrownBy(() -> svc.consent(me, false, true, "nobody")).isInstanceOf(AppException.class);
        svc.consent(me, false, false, "nobody");                                                                // all off: fine
        verify(jdbc, times(1)).queryForList(anyString(), any(SqlParameterSource.class));                          // only the all-off call reached K2
    }

    @Test
    void consentIsUnchangedForAnAccountWithABirthDateOrAnOlderLegacyOne() {
        when(jdbc.queryForList(anyString(), any(SqlParameterSource.class))).thenReturn(List.of(Map.of("id", me)));
        evidence(false, SINCE.plusSeconds(3600));
        svc.consent(me, true, true, "everyone");
        evidence(true, SINCE.minusSeconds(86_400));
        svc.consent(me, true, true, "everyone");
    }

    @Test
    void storeEdgesStoresNothingForAnAgeUnknownAccount() {
        evidence(true, SINCE.plusSeconds(10));
        assertThat(svc.storeEdges(me, List.of("+9647501234567"))).isZero();
        verify(jdbc, never()).queryForList(anyString(), any(SqlParameterSource.class));
    }
}
