package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.moderation.repository.ModerationCaseRepository;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.moderation.service.ModerationApplierRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The post-style publication hold for RESEARCH papers and Q&A ANSWERS (docs/moderation/MODERATION_WORKFLOW.md §research/Q&A):
 * in ENFORCE, a paper or answer whose media is not approved yet is not public — not listed, not indexed, not notified —
 * until ALL of its media is approved. If one of its files is rejected, the item is rejected with it.
 *
 * <p>No new visibility state is invented: these items already have a moderation hold ({@code moderation_status} PENDING,
 * which every read path honours) and a single release path — their text-moderation applier. The gate writes PENDING plus
 * one {@code moderation_content_waits} row per unapproved asset; when the last wait clears it calls the same applier
 * {@code onApproved} a human approval would (unless text moderation still holds the item), and {@code onRejected} when a
 * file is rejected. Questions carry no media of their own, so they need no media hold.</p>
 *
 * <p>BF3: media added to an ALREADY public paper or answer (a later cover / promo / media / source / attachment upload)
 * holds the WHOLE item again, with edit semantics: it leaves the public surface until every new file is approved, then
 * comes back as an edit (no second first-publication fan-out). See {@code ResearchServiceImpl.holdPublishedForNewMedia}
 * and {@code QuestionServiceImpl.holdPublishedAnswerForNewMedia}. The release is told apart from a text verdict by the
 * stub's reason code {@link #MEDIA_DECISION}.</p>
 */
@Slf4j
@Service
public class ContentMediaGate {

    private static final Pattern KEY_ASSET = Pattern.compile("(?:^|/)(?:media|images|videos)/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})(?:/|$)");

    /** Reason code of the stub case a media-only release or rejection is applied with. */
    public static final String MEDIA_DECISION = "MEDIA_DECISION";

    private final WorkflowProperties props;
    private final MediaHoldService holds;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectProvider<ModerationApplierRegistry> appliers;
    private final ModerationCaseRepository cases;

    public ContentMediaGate(WorkflowProperties props, MediaHoldService holds, NamedParameterJdbcTemplate jdbc,
                            ObjectProvider<ModerationApplierRegistry> appliers, ModerationCaseRepository cases) {
        this.props = props; this.holds = holds; this.jdbc = jdbc; this.appliers = appliers; this.cases = cases;
    }

    public boolean enforcing() { return props.getMode().enforcing(); }

    /** Asset ids referenced by these urls / storage keys / ids (any mix; nulls ignored), de-duplicated in order. */
    public static List<UUID> assetsOf(Collection<?> refs) {
        LinkedHashSet<UUID> out = new LinkedHashSet<>();
        if (refs == null) return List.of();
        for (Object r : refs) {
            if (r == null) continue;
            if (r instanceof UUID u) { out.add(u); continue; }
            String s = r.toString().trim();
            if (s.isEmpty()) continue;
            try { out.add(UUID.fromString(s)); continue; } catch (IllegalArgumentException ignored) { }
            Matcher m = KEY_ASSET.matcher(s);
            if (m.find()) out.add(UUID.fromString(m.group(1)));
            else MediaHoldService.assetOfUrl(s).ifPresent(out::add);
        }
        return List.copyOf(out);
    }

    /** The unapproved assets among {@code refs}. Empty unless the workflow is ENFORCING. */
    public List<UUID> unapproved(Collection<?> refs) {
        if (!enforcing()) return List.of();
        return assetsOf(refs).stream().filter(holds::isAssetBlocked).toList();
    }

    /** A paper's media: its research_media assets plus cover / promo video / promo thumbnail. */
    public List<UUID> unapprovedForResearch(UUID researchId, String... urlsAndKeys) {
        if (!enforcing() || researchId == null) return List.of();
        List<Object> refs = new ArrayList<>(Arrays.asList(urlsAndKeys));
        refs.addAll(jdbc.queryForList("SELECT media_asset_id FROM research_media WHERE research_id = :r AND media_asset_id IS NOT NULL",
                Map.of("r", researchId), UUID.class));
        // BF3: uploaded source documents are files too (an unscanned PDF must not go public with the paper).
        refs.addAll(jdbc.queryForList("SELECT s3_key FROM research_sources WHERE research_id = :r AND s3_key IS NOT NULL",
                Map.of("r", researchId), String.class));
        return unapproved(refs);
    }

    /** Records what the held item waits for, then re-checks at once (an asset approved meanwhile must not strand it). */
    public void registerWaits(ModeratedEntityType type, UUID ref, List<UUID> assets) {
        if (assets == null || assets.isEmpty()) return;
        for (UUID a : assets) {
            jdbc.update("INSERT INTO moderation_content_waits (entity_type, entity_ref, asset_id) VALUES (:t, :r, :a) ON CONFLICT DO NOTHING",
                    new MapSqlParameterSource("t", type.name()).addValue("r", ref.toString()).addValue("a", a));
        }
        log.info("[MOD-WF] {} {} held until {} media file(s) are approved", type, ref, assets.size());
        reconcile(type, ref.toString());
    }

    public boolean hasWaits(ModeratedEntityType type, String ref) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM moderation_content_waits WHERE entity_type = :t AND entity_ref = :r",
                Map.of("t", type.name(), "r", ref), Integer.class);
        return n != null && n > 0;
    }

    /** An asset was approved: release the papers / answers that waited only for it. */
    public void onAssetApproved(UUID assetId) {
        for (Map.Entry<ModeratedEntityType, String> e : waitingOn(assetId)) {
            try { reconcile(e.getKey(), e.getValue()); }
            catch (Exception ex) { log.warn("[MOD-WF] could not release {} {} after asset {} approval: {}", e.getKey(), e.getValue(), assetId, ex.getMessage()); }
        }
    }

    /** An asset was rejected: the items that waited for it are rejected too (through their applier: hidden, de-indexed). */
    public void onAssetRejected(UUID assetId) {
        for (Map.Entry<ModeratedEntityType, String> e : waitingOn(assetId)) {
            try {
                appliers.getObject().forType(e.getKey()).ifPresent(a -> a.onRejected(stub(e.getKey(), e.getValue())));
                jdbc.update("DELETE FROM moderation_content_waits WHERE entity_type = :t AND entity_ref = :r", Map.of("t", e.getKey().name(), "r", e.getValue()));
                log.info("[MOD-WF] {} {} rejected because media {} was rejected", e.getKey(), e.getValue(), assetId);
            } catch (Exception ex) {
                log.warn("[MOD-WF] could not reject {} {} after asset {} rejection: {}", e.getKey(), e.getValue(), assetId, ex.getMessage());
            }
        }
    }

    /** Drops waits whose asset is now public; releases the item when none remain and its text is not held. Idempotent. */
    public void reconcile(ModeratedEntityType type, String ref) {
        List<UUID> assets = jdbc.queryForList("SELECT asset_id FROM moderation_content_waits WHERE entity_type = :t AND entity_ref = :r",
                Map.of("t", type.name(), "r", ref), UUID.class);
        for (UUID a : assets) {
            if (!holds.isAssetBlocked(a)) {
                jdbc.update("DELETE FROM moderation_content_waits WHERE entity_type = :t AND entity_ref = :r AND asset_id = :a",
                        new MapSqlParameterSource("t", type.name()).addValue("r", ref).addValue("a", a));
            }
        }
        if (hasWaits(type, ref)) return;
        boolean textHeld = cases.findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(type, ref)
                .map(c -> c.getStatus() == ModerationStatus.PENDING || c.getStatus() == ModerationStatus.IN_REVIEW).orElse(false);
        if (textHeld) return;                    // the text verdict's own applier call publishes once it clears
        appliers.getObject().forType(type).ifPresent(a -> a.onApproved(stub(type, ref)));
    }

    /** Sweeper safety net: waits whose asset was decided while no event was delivered. */
    public int reconcileAll(int limit) {
        List<Map.Entry<ModeratedEntityType, String>> items = jdbc.query(
                "SELECT DISTINCT entity_type, entity_ref FROM moderation_content_waits ORDER BY entity_type, entity_ref LIMIT :l",
                Map.of("l", limit), (rs, i) -> Map.entry(ModeratedEntityType.valueOf(rs.getString(1)), rs.getString(2)));
        int n = 0;
        for (Map.Entry<ModeratedEntityType, String> e : items) {
            try { reconcile(e.getKey(), e.getValue()); n++; } catch (Exception ex) { log.debug("[MOD-WF] reconcile of {} {} failed: {}", e.getKey(), e.getValue(), ex.getMessage()); }
        }
        return n;
    }

    private List<Map.Entry<ModeratedEntityType, String>> waitingOn(UUID assetId) {
        return jdbc.query("SELECT entity_type, entity_ref FROM moderation_content_waits WHERE asset_id = :a", Map.of("a", assetId),
                (rs, i) -> Map.entry(ModeratedEntityType.valueOf(rs.getString(1)), rs.getString(2)));
    }

    /** The appliers read only the entity type and ref; the stub carries the media reason for their logs. */
    private static ModerationCase stub(ModeratedEntityType type, String ref) {
        return ModerationCase.builder().entityType(type).entityRef(ref).decidedBy("media-workflow").reasonCode(MEDIA_DECISION).build();
    }
}
