package ak.dev.nibras.app.signup.jobs;

import ak.dev.nibras.app.signup.data.SignupQueries;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;

/**
 * Nightly clean-up (BRIEF C12): expired sign-up sessions and name holds, old under-13 cooldowns, contact numbers not refreshed for 90 days,
 * old upload flags; and (C13) people who turned 18 become adults. Logs carry counts only.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SignupMaintenanceJob {

    private final NamedParameterJdbcTemplate jdbc;

    @Scheduled(cron = "${nibras.signup.maintenance.cron:0 20 3 * * *}", zone = "UTC")
    public void run() {
        try {
            Map<String, Object> r = jdbc.queryForMap(SignupQueries.C12_CLEANUP, Map.of());
            log.info("[SIGNUP-JOB] removed sessions={} holds={} cooldowns={} contactNumbers={} flags={}",
                    r.get("sessions"), r.get("holds"), r.get("cooldowns"), r.get("edges"), r.get("flags"));
        } catch (RuntimeException e) {
            log.warn("[SIGNUP-JOB] clean-up failed: {}", e.getClass().getSimpleName());
        }
        try {
            int n = jdbc.queryForList(SignupQueries.C13_PROMOTE_MINORS, Map.of("today", LocalDate.now(ZoneOffset.UTC).toString())).size();
            if (n > 0) log.info("[SIGNUP-JOB] {} account(s) turned 18", n);
        } catch (RuntimeException e) {
            log.warn("[SIGNUP-JOB] age update failed: {}", e.getClass().getSimpleName());
        }
    }
}
