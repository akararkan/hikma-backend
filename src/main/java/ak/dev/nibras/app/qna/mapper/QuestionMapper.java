package ak.dev.nibras.app.qna.mapper;

import ak.dev.nibras.app.common.cache.CounterCache;
import ak.dev.nibras.app.common.util.TimeDisplayUtil;
import ak.dev.nibras.app.qna.dto.response.*;
import ak.dev.nibras.app.qna.entity.*;
import ak.dev.nibras.app.qna.enums.AnswerReactionType;
import ak.dev.nibras.app.qna.enums.QuestionStatus;
import ak.dev.nibras.app.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class QuestionMapper {

    private final CounterCache counterCache;
    private final ak.dev.nibras.app.media.service.MediaVariantHydrator variantHydrator;

    private static long nz(Long v) { return v == null ? 0L : v; }

    public QuestionResponse toQuestionResponse(Question question) {
        return toQuestionResponse(question, false, null);
    }

    /**
     * Block-aware overload that lets the service pass a pre-resolved
     * {@code isSaved} flag so listing endpoints can do one batched lookup
     * instead of N+1 round trips.
     */
    public QuestionResponse toQuestionResponse(Question question, boolean isSaved) {
        return toQuestionResponse(question, isSaved, null);
    }

    /**
     * Saved-list overload: also carries the bookmark timestamp (from the
     * {@code QuestionSave} row's {@code createdAt}) onto the response so the
     * frontend can render "Saved &lt;date&gt;" without an extra fetch.
     */
    public QuestionResponse toQuestionResponse(Question question, boolean isSaved,
                                               java.time.LocalDateTime savedAt) {
        return toQuestionResponse(question, isSaved, savedAt, safeTags(question));
    }

    /** Overload with pre-loaded tags, for callers that batch-loaded them for a whole page. */
    public QuestionResponse toQuestionResponse(Question question, boolean isSaved,
                                               java.time.LocalDateTime savedAt, List<String> tags) {
        User author = question.getAuthor();
        long answers = counterCache.getOr(CounterCache.Kind.QUESTION, question.getId(),
                CounterCache.F_ANSWERS, () -> nz(question.getAnswerCount()));
        // OPEN and ANSWERED both accept answers: ANSWERED only means "has at least one answer" (there are no
        // accepted answers any more). Only CLOSED / ARCHIVED, a locked thread or the per-question cap stop it —
        // the same rule the answer-create guard in QuestionServiceImpl enforces.
        boolean acceptsNewAnswers = (question.getStatus() == QuestionStatus.OPEN
                        || question.getStatus() == QuestionStatus.ANSWERED)
                && !question.isAnswersLocked()
                && (question.getMaxAnswers() == null || answers < question.getMaxAnswers());
        return new QuestionResponse(
                question.getId(),
                author.getId(),
                author.getUsername(),
                author.getFullName(),
                author.getProfileImage(),
                question.getTitle(),
                question.getBody(),
                question.getStatus(),
                answers,
                counterCache.getOr(CounterCache.Kind.QUESTION, question.getId(),
                        CounterCache.F_VIEWS, () -> nz(question.getViewCount())),
                counterCache.getOr(CounterCache.Kind.QUESTION, question.getId(),
                        CounterCache.F_SAVES, () -> nz(question.getSaveCount())),
                question.isAnswersLocked(),
                question.getMaxAnswers(),
                acceptsNewAnswers,
                isSaved,
                question.getCreatedAt(),
                question.getUpdatedAt(),
                TimeDisplayUtil.timeAgo(question.getCreatedAt()),
                TimeDisplayUtil.formattedDate(question.getCreatedAt()),
                savedAt,
                tags == null ? List.of() : tags,
                question.getKeywords(),
                question.getTopics(),
                question.getVersion(),
                ak.dev.nibras.app.common.security.ContentAccessPolicy.capabilities(ak.dev.nibras.app.security.SecurityUtils.getCurrentUser().orElse(null), author.getId()),
                coverOf(question, author.getId())
        );
    }

    /**
     * The question's cover as THIS viewer may see it (docs/qna/QNA_V2.md §4). The variant set is batch-loaded with the
     * page ({@code Question.REL_COVER}); an asset that is not approved yet comes back "hidden" (no files), and one that
     * no longer exists was removed (rejected). Everyone but the author gets nothing until it is approved.
     */
    private QuestionCoverResponse coverOf(Question question, UUID authorId) {
        UUID coverId = question.getCoverMediaId();
        if (coverId == null) return null;
        UUID viewer = ak.dev.nibras.app.security.SecurityUtils.getCurrentUser().map(User::getId).orElse(null);
        boolean author = viewer != null && viewer.equals(authorId);
        var set = question.coverSet();
        if (set == null) {                         // asset deleted (rejected / removed)
            return author ? new QuestionCoverResponse(coverId, null, null, null, null, null, null, null, null, "REJECTED") : null;
        }
        if (set.hidden()) {                        // waiting for moderation
            return author ? new QuestionCoverResponse(coverId, null, set.width(), set.height(), ratio(set.width(), set.height()),
                    null, null, null, null, "PENDING_REVIEW") : null;
        }
        java.util.Map<String, String> v = set.variants() == null ? java.util.Map.of() : set.variants();
        String url = ak.dev.nibras.app.media.dto.MediaVariants.primaryUrl(v);
        if (url == null) {                         // still being processed: nothing displayable yet
            return author ? new QuestionCoverResponse(coverId, null, set.width(), set.height(), ratio(set.width(), set.height()),
                    null, null, null, null, "PENDING_REVIEW") : null;
        }
        return new QuestionCoverResponse(coverId, url, set.width(), set.height(), ratio(set.width(), set.height()),
                set.blurhash(), set.thumbhash(), set.dominantColor(), v, author ? "APPROVED" : null);
    }

    private static Double ratio(Integer w, Integer h) {
        return w == null || h == null || w <= 0 || h <= 0 ? null : Math.round(w * 10000.0 / h) / 10000.0;
    }

    /**
     * Tags are loaded together with the question ({@code QuestionHydrator}).
     * A question that somehow arrives without them maps to an empty list.
     */
    private static List<String> safeTags(Question question) {
        try {
            return question.getTags() == null ? List.of() : new ArrayList<>(question.getTags());
        } catch (RuntimeException lazyOrOther) {
            return List.of();
        }
    }

    public QuestionAnswerResponse toAnswerResponse(QuestionAnswer answer) {
        return toAnswerResponse(answer, null, null);
    }

    /**
     * Block-aware overload that accepts pre-resolved {@code myReaction} and
     * {@code replyCount} so listing endpoints resolve both for the whole page
     * in one query each.
     */
    public QuestionAnswerResponse toAnswerResponse(QuestionAnswer answer,
                                                   AnswerReactionType myReaction,
                                                   Long replyCountOverride) {
        User author = answer.getAuthor();
        boolean deleted = answer.isDeleted();

        List<AnswerAttachmentResponse> attachments = deleted ? Collections.emptyList()
                : mapAttachments(answer.getAttachments());

        List<AnswerSourceResponse> sources = deleted ? Collections.emptyList()
                : mapSources(answer.getSources());

        UUID parentAnswerId = answer.getParentAnswerId() != null
                ? answer.getParentAnswerId()
                : null;
        long replyCount;
        if (replyCountOverride != null) {
            replyCount = replyCountOverride;
        } else if (answer.getReplies() != null) {
            replyCount = answer.getReplies().stream().filter(r -> !r.isDeleted()).count();
        } else {
            replyCount = 0L;
        }

        return new QuestionAnswerResponse(
                answer.getId(),
                answer.getQuestionId(),
                author.getId(),
                author.getUsername(),
                author.getFullName(),
                author.getProfileImage(),
                deleted ? null : answer.getBody(),
                parentAnswerId,
                answer.getReplyToAnswerId(),
                answer.getReplyToUserId(),
                replyCount,
                deleted ? null : answer.getMediaUrl(),
                deleted ? null : answer.getMediaType(),
                deleted ? null : answer.getMediaThumbnailUrl(),
                deleted ? null : answer.getVoiceUrl(),
                deleted ? null : answer.getVoiceDurationSeconds(),
                deleted ? null : answer.getLinks(),
                attachments,
                sources,
                answer.isEdited(),
                answer.getEditedAt(),
                answer.isDeleted(),
                answer.getDeletedAt(),
                // Replies carry no reactions (QNA_V2 §3): the count is omitted, not 0.
                parentAnswerId != null ? null : counterCache.getOr(CounterCache.Kind.ANSWER, answer.getId(),
                        CounterCache.F_REACTIONS, () -> nz(answer.getReactionCount())),
                parentAnswerId != null ? null : myReaction,
                answer.getCreatedAt(),
                answer.getUpdatedAt(),
                TimeDisplayUtil.timeAgo(answer.getCreatedAt()),
                TimeDisplayUtil.formattedDate(answer.getCreatedAt()),
                ak.dev.nibras.app.common.security.ContentAccessPolicy.capabilities(ak.dev.nibras.app.security.SecurityUtils.getCurrentUser().orElse(null), author.getId())
        );
    }

    public AnswerAttachmentResponse toAttachmentResponse(AnswerAttachment attachment) {
        // Single-item path — one bulk load of one asset.
        var sets = attachment.getMediaAssetId() == null
                ? java.util.Map.<java.util.UUID, ak.dev.nibras.app.media.service.MediaVariantHydrator.VariantSet>of()
                : variantHydrator.load(java.util.Set.of(attachment.getMediaAssetId()));
        return toAttachmentResponse(attachment, sets);
    }

    private AnswerAttachmentResponse toAttachmentResponse(
            AnswerAttachment attachment,
            java.util.Map<java.util.UUID, ak.dev.nibras.app.media.service.MediaVariantHydrator.VariantSet> sets) {
        var set = attachment.getMediaAssetId() == null ? null : sets.get(attachment.getMediaAssetId());
        return new AnswerAttachmentResponse(
                attachment.getId(),
                attachment.getAnswerId(),
                attachment.getFileUrl(),
                attachment.getOriginalFileName(),
                attachment.getMimeType(),
                attachment.getMediaType(),
                attachment.getFileSize(),
                attachment.getDisplayOrder(),
                attachment.getCaption(),
                attachment.getDurationSeconds(),
                attachment.getThumbnailUrl(),
                attachment.getCreatedAt(),
                set == null ? java.util.Map.of() : set.variants(),
                set == null ? null : set.processing()
        );
    }

    public AnswerSourceResponse toSourceResponse(AnswerSource source) {
        return new AnswerSourceResponse(
                source.getId(),
                source.getAnswerId(),
                source.getSourceType(),
                source.getTitle(),
                source.getCitationText(),
                source.getUrl(),
                source.getIsbn(),
                source.getFileUrl(),
                source.getOriginalFileName(),
                source.getDisplayOrder(),
                source.getCreatedAt()
        );
    }

    private List<AnswerAttachmentResponse> mapAttachments(List<AnswerAttachment> attachments) {
        if (attachments == null) return Collections.emptyList();
        // ONE variant load for the whole list (no per-row Postgres reads).
        java.util.Set<java.util.UUID> assetIds = new java.util.HashSet<>();
        for (AnswerAttachment a : attachments) {
            if (a.getMediaAssetId() != null) assetIds.add(a.getMediaAssetId());
        }
        var sets = variantHydrator.load(assetIds);
        return attachments.stream()
                .map(a -> toAttachmentResponse(a, sets))
                .toList();
    }

    private List<AnswerSourceResponse> mapSources(List<AnswerSource> sources) {
        if (sources == null) return Collections.emptyList();
        return sources.stream()
                .map(this::toSourceResponse)
                .toList();
    }
}
