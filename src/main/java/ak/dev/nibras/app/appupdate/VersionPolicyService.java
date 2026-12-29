package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.appupdate.AppVersions.PolicyResult;
import ak.dev.nibras.app.appupdate.AppVersions.VersionPolicy;
import ak.dev.nibras.app.appupdate.VersionPolicyStore.AuditRow;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The admin side: validate with the Java port of {@code parsePolicy}, save with the audit line, evict the cache, answer with the saved policy. */
@Slf4j
@Service
public class VersionPolicyService {

    public static final List<String> PLATFORMS = List.of("ios", "android");

    private final VersionPolicyStore store;
    private final VersionPolicyCache cache;

    public VersionPolicyService(VersionPolicyStore store, VersionPolicyCache cache) {
        this.store = store;
        this.cache = cache;
    }

    public static boolean isPlatform(String p) {
        return p != null && PLATFORMS.contains(p);
    }

    /** @return the saved policy as JSON (section 6.1) @throws InvalidPolicyException with the code of the first rule that failed */
    public String save(String platform, Object body, String changedBy) {
        PolicyResult r = AppVersions.parsePolicy(body, platform);
        if (!r.ok()) throw new InvalidPolicyException(r.code());
        VersionPolicy p = r.value();
        try {
            store.save(p, changedBy);
        } catch (DataIntegrityViolationException e) {          // a table constraint is stricter than the rules (for example the 8 KB cap of the notes)
            throw new InvalidPolicyException("rejected_by_database");
        } finally {
            cache.evict(platform);                             // also after a failed write: the next read decides from the database
        }
        log.info("[APP-UPDATE] policy for {} saved", platform);          // no versions, no names: the audit table has them
        return PolicyJson.toJson(p);
    }

    /** The audit trail of one platform as JSON: newest first, {@code before} null for the first write. */
    public String auditJson(String platform, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AuditRow a : store.audit(platform, limit)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.id());
            m.put("platform", a.platform());
            m.put("changedAt", a.changedAt() == null ? null : a.changedAt().toInstant().toString());
            m.put("changedBy", a.changedBy());
            try {
                m.put("before", a.before() == null ? null : PolicyJson.parseAny(a.before()));
                m.put("after", PolicyJson.parseAny(a.after()));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("audit row is not JSON", e);
            }
            out.add(m);
        }
        try {
            return PolicyJson.MAPPER.writeValueAsString(out);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
