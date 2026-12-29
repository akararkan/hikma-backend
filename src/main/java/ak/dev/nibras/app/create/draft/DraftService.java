package ak.dev.nibras.app.create.draft;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.create.CreateProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Drafts (docs/create/CREATE_FLOW.md section 3): opaque client-owned JSON, private to the owner, capped in size and number. */
@Service
public class DraftService {

    static final Set<String> KINDS = Set.of("POST", "REEL", "STORY");

    public record DraftView(UUID id, String kind, JsonNode data, Instant updatedAt) { }
    public record DraftPage(List<DraftView> items, String nextCursor) { }
    public record DraftBody(String kind, JsonNode data) { }

    private final DraftStore store;
    private final CreateProperties props;
    private final ObjectMapper json;

    public DraftService(DraftStore store, CreateProperties props, ObjectMapper json) {
        this.store = store; this.props = props; this.json = json;
    }

    public DraftView put(UUID userId, UUID id, DraftBody body) {
        if (body == null || body.kind() == null || !KINDS.contains(body.kind().toUpperCase(java.util.Locale.ROOT))) {
            throw new BadRequestException("A draft kind is POST, REEL or STORY.", "INVALID_KIND");
        }
        if (body.data() == null || !body.data().isObject()) throw new BadRequestException("A draft needs a data object.", "INVALID_ITEMS");
        String kind = body.kind().toUpperCase(java.util.Locale.ROOT);
        String data = body.data().toString();
        if (data.getBytes(StandardCharsets.UTF_8).length > props.getLimits().getMaxDraftBytes()) {
            throw new AppException("This draft is too large.", HttpStatus.PAYLOAD_TOO_LARGE, "DRAFT_TOO_LARGE");
        }
        boolean mine = store.find(userId, id).isPresent();
        if (!mine) {
            // someone else's id answers like a missing one on read; on write a clash would hijack, so refuse it quietly
            if (store.exists(id)) throw new ResourceNotFoundException("Draft", "id", id);
            if (store.count(userId) >= props.getLimits().getMaxDrafts()) {
                throw new AppException("Too many drafts. Delete one first.", HttpStatus.CONFLICT, "TOO_MANY_DRAFTS");
            }
        }
        if (!store.upsert(id, userId, kind, data)) throw new ResourceNotFoundException("Draft", "id", id);
        return store.find(userId, id).map(this::view).orElseThrow(() -> new ResourceNotFoundException("Draft", "id", id));
    }

    public DraftView get(UUID userId, UUID id) {
        return store.find(userId, id).map(this::view).orElseThrow(() -> new AppException("Draft not found.", HttpStatus.NOT_FOUND, "DRAFT_NOT_FOUND"));
    }

    public DraftPage list(UUID userId, String kind, String cursor, int limit) {
        int n = Math.max(1, Math.min(50, limit));
        Instant before = null;
        if (cursor != null && !cursor.isBlank()) {
            try { before = Instant.parse(cursor); }
            catch (Exception e) { throw new BadRequestException("Invalid cursor.", "INVALID_CURSOR"); }
        }
        String k = kind == null || kind.isBlank() ? null : kind.toUpperCase(java.util.Locale.ROOT);
        List<DraftStore.Draft> rows = store.list(userId, k, before, n + 1);
        boolean more = rows.size() > n;
        List<DraftStore.Draft> page = more ? rows.subList(0, n) : rows;
        return new DraftPage(page.stream().map(this::view).toList(), more ? page.get(page.size() - 1).updatedAt().toString() : null);
    }

    /** Idempotent: a missing draft is already deleted. */
    public void delete(UUID userId, UUID id) { store.delete(userId, id); }

    public int deleteAll(UUID userId) { return store.deleteAll(userId); }

    private DraftView view(DraftStore.Draft d) {
        try { return new DraftView(d.id(), d.kind(), json.readTree(d.dataJson()), d.updatedAt()); }
        catch (Exception e) { return new DraftView(d.id(), d.kind(), json.createObjectNode(), d.updatedAt()); }
    }
}
