package ak.dev.nibras.app.qna.service.impl;

import ak.dev.nibras.app.activity.service.UserActivityService;
import ak.dev.nibras.app.common.enums.AuditAction;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.DuplicateResourceException;
import ak.dev.nibras.app.common.exception.ConflictException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.security.ContentAccessPolicy;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.messages.QnaMessages;
import ak.dev.nibras.app.common.service.FollowingIdsCache;
import ak.dev.nibras.app.common.service.MentionService;
import ak.dev.nibras.app.common.service.SocialGuard;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.service.ContentModerationService;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.post.dto.CursorPage;
import ak.dev.nibras.app.qna.dto.request.*;
import ak.dev.nibras.app.rabbitmq.event.user.MentionSource;
import ak.dev.nibras.app.qna.dto.response.*;
import ak.dev.nibras.app.qna.entity.*;
import ak.dev.nibras.app.qna.enums.AnswerReactionType;
import ak.dev.nibras.app.qna.enums.QuestionStatus;
import ak.dev.nibras.app.qna.mapper.QuestionMapper;
import ak.dev.nibras.app.qna.realtime.QnaRealtimeBroadcaster;
import ak.dev.nibras.app.qna.realtime.QnaRealtimeEvent;
import ak.dev.nibras.app.qna.realtime.QnaRealtimeEventType;
import ak.dev.nibras.app.qna.realtime.QuestionViewTracker;
import ak.dev.nibras.app.qna.repository.*;
import ak.dev.nibras.app.qna.service.QuestionService;
import ak.dev.nibras.app.rabbitmq.publisher.QuestionEventPublisher;
import ak.dev.nibras.app.share.ShareLinkInfo;
import ak.dev.nibras.app.research.enums.MediaType;
import ak.dev.nibras.app.research.enums.SourceType;
import ak.dev.nibras.app.research.service.S3StorageService;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class QuestionServiceImpl implements QuestionService {

    private final QuestionRepository questionRepository;
    private final ak.dev.nibras.app.knowledge.topics.TopicLinks topicLinks;
    private final QuestionAnswerRepository answerRepository;
    private final AnswerAttachmentRepository attachmentRepository;
    private final AnswerSourceRepository sourceRepository;
    private final AnswerReactionRepository reactionRepository;
    private final QuestionSaveRepository saveRepository;
    private final UserRepository userRepository;
    private final UserFollowRepository followRepository;
    private final UserBlockRepository blockRepository;
    private final QuestionMapper mapper;
    private final QuestionEventPublisher eventPublisher;
    private final S3StorageService storageService;
    private final ak.dev.nibras.app.media.service.MediaIngestService mediaIngest;
    /** ENFORCE: an answer whose inline media / voice is not approved yet stays unpublished until it is. */
    private final ak.dev.nibras.app.moderation.workflow.ContentMediaGate contentMediaGate;
    private final ak.dev.nibras.app.media.repository.MediaAssetRepository coverAssets;
    private final ak.dev.nibras.app.post.cassandra.service.PostMediaResolver coverResolver;
    private final MentionService mentionService;
    private final SocialGuard socialGuard;
    private final FollowingIdsCache followingIdsCache;
    private final QnaRealtimeBroadcaster realtime;
    private final QuestionViewTracker viewTracker;
    private final ak.dev.nibras.app.share.FrontendUrlResolver frontendUrlResolver;
    private final UserActivityService userActivityService;
    private final ak.dev.nibras.app.common.cache.CounterCache counterCache;
    private final ak.dev.nibras.app.common.cache.RateLimiter rateLimiter;
    /** Feed v2: a published answer is friend activity ("X answered this question"). */
    private final ak.dev.nibras.app.feed.social.FeedSignals feedSignals;
    private final ak.dev.nibras.app.qna.search.service.QnaSearchService qnaSearch;
    private final ak.dev.nibras.app.qna.search.service.AnswerSearchService answerSearch;
    private final ak.dev.nibras.app.common.tag.service.ContentTagService contentTagService;
    private final ak.dev.nibras.app.common.cache.DedupGuard dedupGuard;
    private final ak.dev.nibras.app.qna.repository.QuestionViewRepository questionViewRepository;
    private final ak.dev.nibras.app.user.repository.NotificationRepository notificationRepository;
    /** Automated text moderation (docs/moderation/) — questions and answers both go through it. */
    private final ContentModerationService contentModeration;


    // Self-reference for proxy-mediated calls (so REQUIRES_NEW takes effect on internal calls).
    @Autowired @Lazy
    private QuestionService self;

    // ══════════════════════════════════════════════════════════════════════════
    //  QUESTIONS
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @Transactional
    public QuestionResponse createQuestion(CreateQuestionRequest request, UUID authorId) {
        User author = findScholarOrThrow(authorId);
        List<Integer> topicIds = topicLinks.validate(request.getTopicIds());

        java.util.Set<String> normTags =
                ak.dev.nibras.app.common.tag.service.ContentTagService.normalize(request.getTags());

        Question question = Question.builder()
                .author(author)
                .title(request.getTitle().trim())
                .body(request.getBody().trim())
                .keywords(request.getKeywords())
                .tags(normTags)
                .status(ak.dev.nibras.app.qna.enums.QuestionStatus.OPEN)
                .answerCount(0L)
                .answersLocked(request.isAnswersLocked())
                .maxAnswers(request.getMaxAnswers())
                .coverMediaId(validateCover(request.getCoverMediaId(), authorId))
                .build();

        // The id is generated when the row is inserted, so unlike the Cassandra
        // surfaces the ref does not exist before the row does. We do
        // not have to: submission runs REQUIRES_NEW, so the case row and the
        // evidence it holds survive while a CONTENT_REJECTED unwinds this
        // transaction and leaves no question behind at all.
        question = questionRepository.save(question);
        storeTags(question);
        if (topicIds != null && !topicIds.isEmpty()) fileUnderTopics(question, topicIds);

        ModerationOutcome moderation = contentModeration.submitOrThrow(
                ModerationSubmission.of(ModeratedEntityType.QNA_QUESTION,
                                question.getId().toString(), authorId)
                        .field("title", question.getTitle())
                        .field("body", question.getBody())
                        .field("keywords", question.getKeywords())
                        .fields("tag", normTags));
        question.setModerationStatus(moderation.status());
        question.setModerationDecidedAt(LocalDateTime.now());
        questionRepository.save(question);

        if (moderation.held()) {
            // Written, not published. Nothing below has run, so there is nothing
            // to unwind — QnaQuestionModerationApplier runs the whole block when
            // the verdict lands.
            log.debug("[QNA] question {} held for moderation ({}), publication deferred",
                    question.getId(), moderation.status());
            return mapper.toQuestionResponse(question);
        }

        publishQuestion(question);
        return mapper.toQuestionResponse(question);
    }

    /**
     * Everything that makes a question visible beyond its author: the
     * {@code QuestionCreatedEvent}, the Cassandra tag fan-out, the activity
     * record, the @mention pings and the Elasticsearch document.
     *
     * <p>Extracted so {@code QnaQuestionModerationApplier} runs the identical
     * steps when a held question clears later, rather than a second copy that
     * can drift.</p>
     */
    @Override
    @Transactional
    public void publishQuestionSideEffects(UUID questionId) {
        Question question = questionRepository.findById(questionId).orElse(null);
        if (question == null) return;
        publishQuestion(question);
    }

    private void publishQuestion(Question question) {
        User author = question.getAuthor();
        UUID authorId = author.getId();
        // Force-init the lazy tag collection inside the tx: the async indexer
        // runs on another thread with no session and would blow up on it.
        java.util.Set<String> tags = new java.util.LinkedHashSet<>(question.getTags());

        if (question.getPublishedAt() == null) {
            eventPublisher.publishQuestionCreated(question);

            // Fan out tags to the Cassandra trending/tag-feed subsystem.
            contentTagService.tag(
                    ak.dev.nibras.app.common.tag.ContentType.QUESTION,
                    question.getId(), authorId, question.getTitle(),
                    tagInstant(question), tags);

            userActivityService.recordQnaQuestionCreated(authorId, question.getId());

            // @mentions in the question title + body — @followers fan-out allowed
            // because creating a question is a top-level publication.
            String mentionText = joinForMention(question.getTitle(), question.getBody());
            if (mentionText != null) {
                mentionService.scanAndPublish(
                        mentionText,
                        MentionSource.QUESTION,
                        question.getId(),
                        null,
                        authorId,
                        author.getUsername(),
                        /* allowFollowersToken */ true);
            }

            question.setPublishedAt(LocalDateTime.now());
            questionRepository.save(question);
        } else {
            // Released from a hold an edit caused. The create-time announcements
            // already went out once; what is stale is the tag feed and whatever
            // the live viewers of this question are still rendering.
            contentTagService.retag(
                    ak.dev.nibras.app.common.tag.ContentType.QUESTION,
                    question.getId(), authorId, question.getTitle(),
                    tagInstant(question), tags);
            realtime.broadcast(QnaRealtimeEvent.builder()
                    .eventType(QnaRealtimeEventType.QUESTION_UPDATED)
                    .questionId(question.getId())
                    .actorId(authorId)
                    .actorUsername(author.getUsername())
                    .actorAvatarUrl(author.getProfileImage())
                    .body(question.getBody())
                    .build());
        }

        qnaSearch.indexAsync(question);
    }

    /**
     * Everything written before the moderation pipeline existed carries no
     * publication stamp even though it is plainly published. Backfill it on the
     * way into an edit, or a hold on that edit would let the applier mistake the
     * eventual re-approval for a first publication and re-announce the question.
     */
    private static void backfillPublishedAt(Question question) {
        if (question.getPublishedAt() == null && !question.isModerationHeld()) {
            question.setPublishedAt(question.getCreatedAt() != null
                    ? question.getCreatedAt() : LocalDateTime.now());
        }
    }

    @Override
    @Transactional
    public QuestionResponse editQuestion(UUID questionId, EditQuestionRequest request, UUID requesterId) {
        return editQuestion(questionId, request, requesterId, null);
    }

    @Override
    @Transactional
    public QuestionResponse editQuestion(UUID questionId, EditQuestionRequest request, UUID requesterId,
                                         Long expectedVersion) {
        Question question = findQuestionOrThrow(questionId);

        if (!canManageQuestion(question, requesterId)) {
            throw new ForbiddenException(QnaMessages.EDIT_OWN_QUESTION_MSG);
        }
        ak.dev.nibras.app.common.web.Versions.require(expectedVersion, question.getVersion());

        // QNA_V2 §4 — cover: replace with a validated image of the author's, or remove. Author only (checked above).
        if (request.getCoverMediaId() != null) {
            question.setCoverMediaId(validateCover(request.getCoverMediaId(), requesterId));
        } else if (Boolean.TRUE.equals(request.getRemoveCover())) {
            question.setCoverMediaId(null);
        }

        // Capture the prior text (title + body) so the mention delta scan
        // ignores handles that were already in the question.
        String previousMentionText = joinForMention(question.getTitle(), question.getBody());

        boolean titleChanged = false;
        if (request.getTitle() != null) {
            if (request.getTitle().isBlank()) {
                throw new BadRequestException(QnaMessages.EMPTY_TITLE_MSG, QnaMessages.EMPTY_TITLE);
            }
            String newTitle = request.getTitle().trim();
            if (!newTitle.equals(question.getTitle())) titleChanged = true;
            question.setTitle(newTitle);
        }
        if (request.getBody() != null) {
            if (request.getBody().isBlank()) {
                throw new BadRequestException(QnaMessages.EMPTY_BODY_MSG, QnaMessages.EMPTY_BODY);
            }
            question.setBody(request.getBody().trim());
        }
        if (request.getAnswersLocked() != null) {
            question.setAnswersLocked(request.getAnswersLocked());
        }
        if (request.getMaxAnswers() != null) {
            question.setMaxAnswers(request.getMaxAnswers() <= 0 ? null : request.getMaxAnswers());
        }
        if (request.getKeywords() != null) {
            question.setKeywords(request.getKeywords());
        }
        boolean tagsChanged = false;
        java.util.Set<String> normTags = null;
        if (request.getTags() != null) {
            normTags = ak.dev.nibras.app.common.tag.service.ContentTagService.normalize(request.getTags());
            question.getTags().clear();
            question.getTags().addAll(normTags);
            storeTags(question);
            tagsChanged = true;
        }
        List<Integer> topicIds = topicLinks.validate(request.getTopicIds());
        if (topicIds != null) fileUnderTopics(question, topicIds);

        // §5.5 — the edited text re-enters moderation. Without this, blocked
        // wording could be laundered in by posting something benign and
        // immediately PATCHing it. A rejection throws CONTENT_REJECTED, which
        // rolls this transaction back and leaves the stored question untouched —
        // the closest honest equivalent of "keep serving the old revision", since
        // questions carry no version history to fall back on.
        boolean textTouched = titleChanged || request.getBody() != null
                || request.getKeywords() != null || tagsChanged;
        if (textTouched) {
            backfillPublishedAt(question);
            ModerationOutcome moderation = contentModeration.submitOrThrow(
                    ModerationSubmission.of(ModeratedEntityType.QNA_QUESTION,
                                    question.getId().toString(), question.getAuthor().getId())
                            .field("title", question.getTitle())
                            .field("body", question.getBody())
                            .field("keywords", question.getKeywords())
                            .fields("tag", question.getTags()));
            question.setModerationStatus(moderation.status());
            question.setModerationDecidedAt(LocalDateTime.now());
        }

        question.audit(AuditAction.UPDATE, "Edited question");
        question = questionRepository.save(question);

        if (question.isModerationHeld()) {
            // The edit is stored but announces nothing: no retag, no broadcast of
            // the new body, no mention pings. indexAsync sees the held state and
            // pulls the now-stale document rather than refreshing it, so search
            // cannot serve text nobody is allowed to read yet.
            log.info("[QNA] question {} edit re-entered moderation ({})",
                    questionId, question.getModerationStatus());
            question.getTags().size();
            qnaSearch.indexAsync(question);
            return mapper.toQuestionResponse(question);
        }

        if (question.getPublishedAt() == null) {
            // The question was still held from its create and this edit is what
            // cleared it. What it needs is the create-time announcements that
            // never fired, not the edit ones — nobody has seen it yet, so there
            // is no "updated" for them to hear about.
            publishQuestion(question);
            return mapper.toQuestionResponse(question);
        }

        // Rebuild the Cassandra tag index only when the tag set actually changed.
        if (tagsChanged) {
            contentTagService.retag(
                    ak.dev.nibras.app.common.tag.ContentType.QUESTION,
                    question.getId(), question.getAuthor().getId(), question.getTitle(),
                    tagInstant(question), normTags);
        } else if (titleChanged) {
            // Title changed but tags didn't — refresh only the denormalised
            // preview on every content_by_tag row for this question.
            contentTagService.refreshTitlePreview(question.getId(), question.getTitle());
        }

        User author = question.getAuthor();
        realtime.broadcast(QnaRealtimeEvent.builder()
                .eventType(QnaRealtimeEventType.QUESTION_UPDATED)
                .questionId(question.getId())
                .actorId(requesterId)
                .actorUsername(author.getUsername())
                .actorAvatarUrl(author.getProfileImage())
                .body(question.getBody())
                .build());

        // Mention delta — only newly added @-handles get a notification.
        mentionService.scanAndPublishDelta(
                previousMentionText,
                joinForMention(question.getTitle(), question.getBody()),
                MentionSource.QUESTION,
                question.getId(),
                null,
                requesterId,
                author.getUsername());

        // Force-init the lazy tag collection inside the tx so the async indexer
        // (separate thread, no session) can read it without a lazy-init error.
        question.getTags().size();
        qnaSearch.indexAsync(question);

        return mapper.toQuestionResponse(question);
    }

    @Override
    @Transactional(readOnly = true)
    public QuestionResponse getQuestion(UUID questionId) {
        return getQuestion(questionId, null);
    }

    @Override
    @Transactional(readOnly = true)
    public QuestionResponse getQuestion(UUID questionId, UUID viewerId) {
        Question q = findQuestionOrThrow(questionId);
        if (viewerId != null
                && q.getAuthor() != null
                && socialGuard.isBlockedBetween(viewerId, q.getAuthor().getId())) {
            // Hide existence — same shape as a missing question for blocked viewers.
            throw new ResourceNotFoundException("Question", "id", questionId);
        }
        requireModerationVisible(q, viewerId);
        return mapper.toQuestionResponse(q, isQuestionSaved(questionId, viewerId));
    }

    @Override
    @Transactional(readOnly = true)
    public QuestionResponse getQuestion(UUID questionId, UUID viewerId, String viewerKey) {
        Question q = findQuestionOrThrow(questionId);
        if (viewerId != null
                && q.getAuthor() != null
                && socialGuard.isBlockedBetween(viewerId, q.getAuthor().getId())) {
            throw new ResourceNotFoundException("Question", "id", questionId);
        }
        requireModerationVisible(q, viewerId);
        // View bump runs in a separate write tx so the read path stays readOnly.
        // Routed through the proxy so REQUIRES_NEW actually applies.
        self.recordView(questionId, viewerId, viewerKey);
        return mapper.toQuestionResponse(q, isQuestionSaved(questionId, viewerId));
    }

    /**
     * Detail-page equivalent of the moderation predicate the feed queries carry.
     * {@code findQuestionOrThrow} is shared with the author-only write paths, so
     * the gate sits here rather than in the finder. A held question 404s for
     * everyone but its author — the same shape a blocked viewer already gets, so
     * the response never reveals that something is sitting in review.
     */
    private static void requireModerationVisible(Question question, UUID viewerId) {
        if (!question.isModerationHeld()) return;
        if (viewerId != null && question.getAuthor() != null
                && viewerId.equals(question.getAuthor().getId())) {
            return;
        }
        throw new ResourceNotFoundException("Question", "id", question.getId());
    }

    private boolean isQuestionSaved(UUID questionId, UUID viewerId) {
        if (viewerId == null) return false;
        QuestionSaveId sid = new QuestionSaveId();
        sid.setQuestionId(questionId);
        sid.setUserId(viewerId);
        return saveRepository.existsById(sid);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordView(UUID questionId, UUID viewerId, String viewerKey) {
        try {
            // Authed viewer → count once per (question, user) FOREVER (durable
            // question_views ledger). Anonymous viewer → 1h Redis dedupe on the
            // request fingerprint.
            if (!viewTracker.shouldCount(questionId, viewerId, viewerKey)) return;

            questionRepository.incrementViewCount(questionId);

            // Read fresh count, write through to Redis (so feeds and detail
            // pages read the live number), then broadcast.
            Long freshCount = questionRepository.findById(questionId)
                    .map(Question::getViewCount)
                    .orElse(null);
            if (freshCount != null) {
                counterCache.set(ak.dev.nibras.app.common.cache.CounterCache.Kind.QUESTION,
                        questionId, ak.dev.nibras.app.common.cache.CounterCache.F_VIEWS, freshCount);
                realtime.broadcast(QnaRealtimeEvent.builder()
                        .eventType(QnaRealtimeEventType.VIEW_COUNT_UPDATED)
                        .questionId(questionId)
                        .actorId(viewerId)
                        .questionViewCount(freshCount)
                        .build());
            }
        } catch (Exception e) {
            // View counts are best-effort; never let a counter failure break a read.
            log.warn("Failed to bump view count for question {}: {}", questionId, e.getMessage());
        }
    }

    @Override
    @Transactional(readOnly = true)
    public Page<QuestionResponse> getQuestionFeed(Pageable pageable) {
        return getFeed(pageable);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<QuestionResponse> getFeed(Pageable pageable) {
        return getFeed(null, pageable);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<QuestionResponse> getFeed(UUID viewerId, Pageable pageable) {
        List<UUID> blocked = viewerId == null ? List.of() : socialGuard.findRelatedBlockedIds(viewerId);
        Page<Question> page = blocked.isEmpty()
                ? questionRepository.findFeed(viewerId, pageable)
                : questionRepository.findFeedExcluding(viewerId, blocked, pageable);
        return mapQuestionsWithSaves(page, viewerId);
    }

    @Override
    @Transactional(readOnly = true)
    public CursorPage<QuestionResponse> getFeedCursor(LocalDateTime cursor, int limit) {
        return getFeedCursor(null, cursor, limit);
    }

    @Override
    @Transactional(readOnly = true)
    public List<QuestionResponse> toResponses(List<Question> rows, UUID viewerId) {
        if (rows.isEmpty()) return List.of();
        java.util.Set<UUID> savedIds = viewerId == null
                ? java.util.Collections.emptySet()
                : saveRepository.findSavedQuestionIds(viewerId, rows.stream().map(Question::getId).toList());
        return rows.stream().map(q -> mapper.toQuestionResponse(q, savedIds.contains(q.getId()))).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public CursorPage<QuestionResponse> getFeedCursor(UUID viewerId, LocalDateTime cursor, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 50));
        var pageReq = org.springframework.data.domain.PageRequest.of(0, safeLimit + 1);
        List<UUID> blocked = viewerId == null ? List.of() : socialGuard.findRelatedBlockedIds(viewerId);
        List<Question> rows;
        if (blocked.isEmpty()) {
            rows = (cursor == null)
                    ? questionRepository.findFeedFirstPage(viewerId, pageReq)
                    : questionRepository.findFeedAfter(viewerId, cursor, pageReq);
        } else {
            rows = (cursor == null)
                    ? questionRepository.findFeedFirstPageExcluding(viewerId, blocked, pageReq)
                    : questionRepository.findFeedAfterExcluding(viewerId, cursor, blocked, pageReq);
        }

        boolean hasMore = rows.size() > safeLimit;
        if (hasMore) rows = rows.subList(0, safeLimit);

        java.util.Set<UUID> savedIds = (viewerId == null || rows.isEmpty())
                ? java.util.Collections.emptySet()
                : saveRepository.findSavedQuestionIds(viewerId,
                        rows.stream().map(Question::getId).toList());

        List<QuestionResponse> items = rows.stream()
                .map(q -> mapper.toQuestionResponse(q, savedIds.contains(q.getId())))
                .toList();
        LocalDateTime nextCursor = hasMore && !items.isEmpty()
                ? rows.get(rows.size() - 1).getCreatedAt()
                : null;

        return CursorPage.<QuestionResponse>builder()
                .items(items)
                .nextCursor(nextCursor)
                .hasMore(hasMore)
                .build();
    }

    @Override
    @Transactional(readOnly = true)
    public Page<QuestionResponse> getFollowingFeed(UUID userId, Pageable pageable) {
        // Cached, block-filtered following set — no per-row block scan and a
        // 1-min Redis hit on the hot scroll path.
        List<UUID> cached = followingIdsCache.getFilteredFollowingIds(userId);
        // Always include the viewer's own questions — without this, a user
        // who follows no one sees an empty Following feed even when they
        // themselves have asked questions. The cached list may be immutable,
        // so copy before adding.
        List<UUID> authorIds = new java.util.ArrayList<>(cached.size() + 1);
        authorIds.addAll(cached);
        if (!authorIds.contains(userId)) {
            authorIds.add(userId);
        }
        return mapQuestionsWithSaves(
                questionRepository.findFollowingFeed(userId, authorIds, pageable), userId);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<QuestionResponse> getMyQuestions(UUID authorId, Pageable pageable) {
        // No scholar gate on this READ — a user must always be able to see
        // their own question list, even if they were de-promoted, never had
        // SCHOLAR, or simply haven't posted any (returns an empty page). The
        // SCHOLAR gate stays on the create path (createQuestion), where it
        // belongs. Previously, non-scholars hit "Only scholars can post
        // questions" on GET /me, which was misleading and broken UX.
        return mapQuestionsWithSaves(
                questionRepository.findByAuthorIdAndDeletedAtIsNullOrderByCreatedAtDesc(authorId, pageable),
                authorId);
    }

    /**
     * Batch the {@code isSaved} lookup across a feed page so we don't pay an
     * N+1 per-card existsById round trip for logged-in viewers. Anonymous
     * viewers and empty pages short-circuit to {@code isSaved=false}.
     */
    private Page<QuestionResponse> mapQuestionsWithSaves(Page<Question> page, UUID viewerId) {
        if (page.isEmpty()) return page.map(q -> mapper.toQuestionResponse(q, false));
        List<UUID> ids = page.getContent().stream().map(Question::getId).toList();
        // Batch-load tags for the whole page (D1) so feed cards render tags without an N+1.
        Map<UUID, List<String>> tagsByQuestion = loadTagsByQuestionIds(ids);
        java.util.Set<UUID> savedIds = viewerId == null
                ? java.util.Set.of()
                : saveRepository.findSavedQuestionIds(viewerId, ids);
        return page.map(q -> mapper.toQuestionResponse(
                q, savedIds.contains(q.getId()), null,
                tagsByQuestion.getOrDefault(q.getId(), List.of())));
    }

    /** Group the (questionId, tagName) rows from one batch query into per-question tag lists. */
    private Map<UUID, List<String>> loadTagsByQuestionIds(List<UUID> ids) {
        Map<UUID, List<String>> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        for (Object[] row : questionRepository.findTagsByQuestionIds(ids)) {
            out.computeIfAbsent((UUID) row[0], k -> new java.util.ArrayList<>())
               .add((String) row[1]);
        }
        return out;
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  ANSWERS
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @Transactional
    public QuestionAnswerResponse addAnswer(UUID questionId, CreateAnswerRequest request, UUID authorId) {
        rateLimiter.checkComment(authorId);
        User author = findAnswerAuthorOrThrow(authorId);
        Question question = findQuestionOrThrow(questionId);

        // Dedup window — double-click / retry safety. Returns the recent matching
        // answer instead of writing a second copy.
        UUID dedupScope = request.getParentAnswerId() != null ? request.getParentAnswerId() : questionId;
        String dedupKind = request.getParentAnswerId() != null ? "qna-reanswer" : "qna-answer";
        if (dedupGuard.isDuplicate(dedupKind, dedupScope, authorId, request.getBody())) {
            QuestionAnswer existing = answerRepository
                    .findRecentByAuthorAndBody(questionId, authorId, request.getBody())
                    .stream().findFirst().orElse(null);
            if (existing != null) return mapper.toAnswerResponse(existing, null, 0L);
        }

        if (question.getStatus() == ak.dev.nibras.app.qna.enums.QuestionStatus.CLOSED
                || question.getStatus() == ak.dev.nibras.app.qna.enums.QuestionStatus.ARCHIVED) {
            throw new BadRequestException(QnaMessages.QUESTION_CLOSED_MSG, QnaMessages.QUESTION_CLOSED);
        }

        if (question.isAnswersLocked()) {
            throw new BadRequestException(QnaMessages.ANSWERS_LOCKED_MSG, QnaMessages.ANSWERS_LOCKED);
        }

        // Block guard — refuse answers / reanswers across any block edge with
        // the question author (and, for reanswers, the parent answer author).
        socialGuard.requireNotBlockedBetween(
                authorId, question.getAuthor().getId(), QnaMessages.ANSWER_BLOCKED_RELATIONSHIP);

        // Resolve parent if this is a reanswer (reply to another answer) —
        // mirrors the post-comment top-level-vs-reply branching.
        QuestionAnswer parent = null;
        UUID replyToAnswerId = null;
        UUID replyToUserId   = null;
        if (request.getParentAnswerId() != null) {
            parent = answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(
                            request.getParentAnswerId(), questionId)
                    .orElseThrow(() -> new ResourceNotFoundException(
                            "Parent answer", "id", request.getParentAnswerId()));
            // Capture the ACTUAL reply target before depth-1 hoisting (E2), so the
            // UI can render "replying to @X" even after the parent is hoisted.
            replyToAnswerId = parent.getId();
            replyToUserId   = parent.getAuthor() != null ? parent.getAuthor().getId() : null;
            // Flat-at-1 server-side guard — if the caller passes the id of a
            // depth-1 reanswer, hoist the parent up to the top-level answer so
            // every reanswer is a sibling under the root. Mirrors the UI rule
            // and prevents a misbehaving client from producing depth-2 trees.
            if (parent.getParentAnswerId() != null) {
                parent = answerRepository.findById(parent.getParentAnswerId()).orElse(parent);
            }
            socialGuard.requireNotBlockedBetween(
                    authorId, parent.getAuthor().getId(), QnaMessages.REANSWER_BLOCKED_RELATIONSHIP);
            // The parent's replyCount is bumped in publishAnswer, not here: it is
            // a public number and a reanswer nobody can read yet must not move it.
            // Reanswers do not count toward maxAnswers — only top-level answers do.
        } else {
            if (question.getMaxAnswers() != null && question.getAnswerCount() >= question.getMaxAnswers()) {
                throw new BadRequestException(
                        QnaMessages.ANSWER_LIMIT_REACHED_MSG.formatted(question.getMaxAnswers()),
                        QnaMessages.ANSWER_LIMIT_REACHED);
            }
        }

        QuestionAnswer answer = QuestionAnswer.builder()
                .question(question)
                .author(author)
                .parentAnswerId(parent == null ? null : parent.getId())
                .body(request.getBody().trim())
                .mediaUrl(request.getMediaUrl())
                .mediaType(request.getMediaType())
                .mediaThumbnailUrl(request.getMediaThumbnailUrl())
                .voiceUrl(request.getVoiceUrl())
                .voiceDurationSeconds(request.getVoiceDurationSeconds())
                .links(request.getLinks())
                .replyToAnswerId(replyToAnswerId)
                .replyToUserId(replyToUserId)
                .build();

        answer = answerRepository.save(answer);

        // Save sources if provided
        if (request.getSources() != null && !request.getSources().isEmpty()) {
            int order = 0;
            for (CreateAnswerSourceRequest srcReq : request.getSources()) {
                AnswerSource source = AnswerSource.builder()
                        .answerId(answer.getId())
                        .sourceType(srcReq.getSourceType())
                        .title(srcReq.getTitle().trim())
                        .citationText(srcReq.getCitationText() != null ? srcReq.getCitationText().trim() : null)
                        .url(srcReq.getUrl())
                        .isbn(srcReq.getIsbn())
                        .displayOrder(order++)
                        .build();
                sourceRepository.save(source);
                answer.getSources().add(source);
            }
        }

        // Automated moderation sits HERE, below the dedup guard, and that
        // placement is the point: the guard's early return above never publishes
        // new text — it replays a row that already carries its own verdict — so
        // every genuinely new body still has to pass through this call. Putting
        // it above the guard would instead re-score (and re-case) the same text
        // on every double-click. A rejection throws, unwinding the answer row and
        // its sources with the transaction; the case row survives on its own.
        ModerationOutcome moderation = contentModeration.submitOrThrow(
                answerSubmission(answer, parent));
        answer.setModerationStatus(moderation.status());
        answer.setModerationDecidedAt(LocalDateTime.now());
        answerRepository.save(answer);

        if (moderation.held()) {
            log.debug("[QNA] answer {} held for moderation ({}), publication deferred",
                    answer.getId(), moderation.status());
            return mapper.toAnswerResponse(answer);
        }

        // Media hold (moderation workflow, ENFORCE only): the text is clear but the answer's inline media or voice note
        // is still being checked. Held like a text hold (PENDING, nothing published) and released by
        // QnaAnswerModerationApplier once every file is approved; rejected with a rejected file.
        java.util.List<UUID> waitingMedia = contentMediaGate.unapproved(java.util.Arrays.asList(
                answer.getMediaUrl(), answer.getMediaS3Key(), answer.getMediaThumbnailUrl(), answer.getVoiceUrl(), answer.getVoiceS3Key()));
        if (!waitingMedia.isEmpty()) {
            answer.setModerationStatus(ak.dev.nibras.app.moderation.enums.ModerationStatus.PENDING);
            answerRepository.save(answer);
            contentMediaGate.registerWaits(ModeratedEntityType.QNA_ANSWER, answer.getId(), waitingMedia);
            log.debug("[QNA] answer {} held until {} media file(s) are approved", answer.getId(), waitingMedia.size());
            return mapper.toAnswerResponse(answerRepository.findById(answer.getId()).orElse(answer));
        }

        publishAnswer(answer);
        return mapper.toAnswerResponse(answer);
    }

    /**
     * The answer's text surface, as one submission. Body, links, every inline
     * citation and every attachment caption are separate fields rather than one
     * concatenation, so the review queue can point at the exact one that fired.
     * A reanswer declares its parent so the queue can render the thread it sits
     * in.
     */
    /**
     * Moderates free text written onto an answer's <em>sub-resources</em> —
     * attachment captions, source titles and citation text.
     *
     * <p>{@link #answerSubmission} already declares these as scored fields when
     * they arrive inline at answer-create. Each also has its own POST/PATCH
     * endpoint afterwards, and without this call "post a clean answer, then PATCH
     * the citation text" bypasses the answer gate entirely — the fields render to
     * every reader through {@code getSources} / {@code getAttachments}, which do
     * nothing but an existence check.</p>
     *
     * <p>Terminal verdict rather than held: neither {@code AnswerSource} nor
     * {@code AnswerAttachment} has a visibility column, so there is nothing to
     * hold them in, and taking a live answer down over a caption edit would be a
     * worse outcome than refusing the edit (the §5.5 "lightweight" option).</p>
     */
    private void moderateAnnotation(UUID answerId, UUID actorId,
                                    String firstName, String firstText,
                                    String secondName, String secondText) {
        if ((firstText == null || firstText.isBlank())
                && (secondText == null || secondText.isBlank())) {
            return;
        }
        contentModeration.submitOrRefuse(
                ModerationSubmission.of(ModeratedEntityType.CONTENT_ANNOTATION,
                                answerId + ":" + firstName, actorId)
                        .parent(answerId.toString())
                        .field(firstName, firstText)
                        .field(secondName == null ? "secondary" : secondName, secondText));
    }

    private static ModerationSubmission answerSubmission(QuestionAnswer answer, QuestionAnswer parent) {
        ModerationSubmission submission = ModerationSubmission.of(
                        ModeratedEntityType.QNA_ANSWER,
                        answer.getId().toString(),
                        answer.getAuthor() == null ? null : answer.getAuthor().getId())
                .parent(parent != null ? parent.getId().toString()
                        : (answer.getQuestionId() == null ? null : answer.getQuestionId().toString()))
                .field("body", answer.getBody())
                .field("links", answer.getLinks());

        if (answer.getSources() != null) {
            List<String> titles = new java.util.ArrayList<>();
            List<String> citations = new java.util.ArrayList<>();
            for (AnswerSource source : answer.getSources()) {
                titles.add(source.getTitle());
                citations.add(source.getCitationText());
            }
            submission.fields("source_title", titles).fields("source_citation", citations);
        }
        if (answer.getAttachments() != null) {
            submission.fields("attachment_caption",
                    answer.getAttachments().stream().map(AnswerAttachment::getCaption).toList());
        }
        return submission;
    }

    /**
     * Everything that makes an answer visible beyond its author: the public
     * counters, the {@code QuestionAnsweredEvent}, the activity record, the
     * @mention pings, the SSE broadcast on {@code GET /{questionId}/stream} and
     * the Elasticsearch document.
     *
     * <p><b>Counters publish, they do not insert.</b> {@code answerCount} and the
     * parent's {@code replyCount} are read by everyone, so bumping them for an
     * answer nobody can see yet would show a question with three answers and one
     * visible. Same for the {@code OPEN → ANSWERED} flip, which badges the
     * question as having been answered. The cost is that a held answer does not
     * consume a {@code maxAnswers} slot, so an author can queue more drafts than
     * the cap — they still cannot make more than the cap visible.</p>
     *
     * <p>Extracted so {@code QnaAnswerModerationApplier} runs the identical steps
     * on a deferred approval. {@code publishedAt} keeps that idempotent: a
     * re-approval after an edit-triggered hold skips the counters (already
     * counted) and broadcasts an edit rather than a second create.</p>
     */
    @Override
    @Transactional
    public void publishAnswerSideEffects(UUID answerId) {
        QuestionAnswer answer = answerRepository.findById(answerId).orElse(null);
        if (answer == null) return;
        publishAnswer(answer);
    }

    private void publishAnswer(QuestionAnswer answer) {
        Question question = answer.getQuestion() != null ? answer.getQuestion()
                : findQuestionOrThrow(answer.getQuestionId());
        QuestionAnswer parent = parentOf(answer);
        User author = answer.getAuthor();
        UUID authorId = author.getId();
        boolean isReanswer = parent != null;
        boolean firstPublication = answer.getPublishedAt() == null;

        Long replyCount = 0L;
        long answerCount = question.getAnswerCount() == null ? 0L : question.getAnswerCount();
        if (firstPublication) {
            if (!isReanswer) {
                // Both writes are atomic UPDATEs and the fresh value is read back
                // with a scalar query. The question object in hand is not saved
                // here, so its stale in-memory count is never written back over
                // the counter.
                questionRepository.adjustAnswerCount(question.getId(), 1);
                // OPEN → ANSWERED only. A question closed or archived while the
                // answer sat in review must not be quietly reopened by its release.
                questionRepository.markAnsweredIfOpen(question.getId());
                Long fresh = questionRepository.findAnswerCount(question.getId());
                answerCount = fresh == null ? answerCount + 1 : fresh;
                counterCache.set(ak.dev.nibras.app.common.cache.CounterCache.Kind.QUESTION,
                        question.getId(), ak.dev.nibras.app.common.cache.CounterCache.F_ANSWERS,
                        answerCount);
            } else {
                answerRepository.updateReplyCount(parent.getId(), 1);
                replyCount = answerRepository.findReplyCount(parent.getId());
                counterCache.set(ak.dev.nibras.app.common.cache.CounterCache.Kind.ANSWER,
                        parent.getId(), ak.dev.nibras.app.common.cache.CounterCache.F_REPLIES,
                        replyCount != null ? replyCount : 0L);
            }

            eventPublisher.publishQuestionAnswered(question, answer);
            if (!isReanswer && !answer.isModerationHeld()) {
                feedSignals.onEntity(authorId, question.getId(), question.getAuthorId(), "QUESTION",
                        ak.dev.nibras.app.feed.core.ActionType.ANSWER, answer.getId(), false, null);
            }

            userActivityService.recordQnaAnswerCreated(
                    authorId, question.getId(), answer.getId(),
                    isReanswer ? parent.getId() : null);

            // @mentions in the answer body — no @followers fan-out from answers. The asker has just been told through
            // QUESTION_ANSWERED (publishQuestionAnswered above), so a reply that starts with their "@name" must not
            // tell them a second time as a mention.
            mentionService.scanAndPublish(
                    answer.getBody(),
                    MentionSource.QUESTION_ANSWER,
                    answer.getId(),
                    question.getId(),
                    authorId,
                    author.getUsername(),
                    /* allowFollowersToken */ false,
                    question.getAuthorId() == null ? java.util.Set.of() : java.util.Set.of(question.getAuthorId()));

            answer.setPublishedAt(LocalDateTime.now());
            answerRepository.save(answer);
        } else if (isReanswer) {
            replyCount = answerRepository.findReplyCount(parent.getId());
        }

        realtime.broadcast(QnaRealtimeEvent.builder()
                // A re-approval is an edit landing late, not a new answer — every
                // subscriber already has the row and would otherwise duplicate it.
                .eventType(!firstPublication ? QnaRealtimeEventType.ANSWER_EDITED
                        : isReanswer ? QnaRealtimeEventType.REANSWER_CREATED
                                     : QnaRealtimeEventType.ANSWER_CREATED)
                .questionId(question.getId())
                .actorId(authorId)
                .actorUsername(author.getUsername())
                .actorAvatarUrl(author.getProfileImage())
                .answerId(answer.getId())
                .parentAnswerId(isReanswer ? parent.getId() : null)
                .answer(answerEventDto(answer))
                .body(answer.getBody())
                .questionAnswerCount(answerCount)
                .answerReplyCount(replyCount)
                .build());

        answerSearch.indexAsync(answer);   // reanswers included — they're content
    }

    /** {@link #backfillPublishedAt(Question)} for answers — same legacy-row reasoning. */
    private static void backfillPublishedAt(QuestionAnswer answer) {
        if (answer.getPublishedAt() == null && !answer.isModerationHeld()) {
            answer.setPublishedAt(answer.getCreatedAt() != null
                    ? answer.getCreatedAt() : LocalDateTime.now());
        }
    }

    @Override
    @Transactional
    public QuestionAnswerResponse addAnswerWithMedia(UUID questionId, CreateAnswerRequest request, UUID authorId,
                                                     MultipartFile media,
                                                     MultipartFile voice) {
        // One-shot upload that mirrors PostCommentService.addCommentWithMedia —
        // upload the media (or voice) to R2 and stamp the URLs onto the request
        // before delegating to addAnswer, so the rest of the answer pipeline
        // (block guards, mentions, realtime, dispatch) runs unchanged.
        if (media != null && !media.isEmpty()) {
            var m = mediaIngest.ingest(media,
                    ak.dev.nibras.app.media.enums.MediaSurface.QNA_ANSWER_MEDIA, authorId,
                    "qna/" + questionId + "/answers/inline");
            request.setMediaUrl(m.url());
            request.setMediaType(m.kind() == ak.dev.nibras.app.media.enums.MediaKind.VIDEO
                    ? "VIDEO" : "IMAGE");
        }
        if (voice != null && !voice.isEmpty()) {
            var v = mediaIngest.ingest(voice,
                    ak.dev.nibras.app.media.enums.MediaSurface.VOICE, authorId,
                    "qna/" + questionId + "/answers/voice");
            request.setVoiceUrl(v.url());
        }
        return addAnswer(questionId, request, authorId);
    }

    @Override
    @Transactional
    public QuestionAnswerResponse editAnswer(UUID questionId, UUID answerId, EditAnswerRequest request, UUID requesterId) {
        Question question = findQuestionOrThrow(questionId);
        QuestionAnswer answer = answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(answerId, questionId)
                .orElseThrow(() -> new ResourceNotFoundException("Answer", "id", answerId));

        if (!canEditAnswer(answer, requesterId)) {
            throw new ForbiddenException(QnaMessages.EDIT_OWN_ANSWER_MSG);
        }

        if (request.getBody() == null || request.getBody().isBlank()) {
            throw new BadRequestException(QnaMessages.EMPTY_ANSWER_MSG, QnaMessages.EMPTY_ANSWER);
        }

        String previousBody = answer.getBody();
        answer.setBody(request.getBody().trim());
        answer.setEdited(true);
        answer.setEditedAt(LocalDateTime.now());

        // §5.5 — re-score the edited body, so text that would have been blocked
        // on create cannot be introduced by editing a clean answer afterwards. A
        // rejection throws and the rollback restores the previous wording.
        backfillPublishedAt(answer);
        ModerationOutcome moderation = contentModeration.submitOrThrow(
                answerSubmission(answer, parentOf(answer)));
        answer.setModerationStatus(moderation.status());
        answer.setModerationDecidedAt(LocalDateTime.now());

        answer.audit(AuditAction.UPDATE, "Edited answer");
        answer = answerRepository.save(answer);

        if (answer.isModerationHeld()) {
            // Back under review: the edit is stored but nothing announces it —
            // no SSE push of the new body to the question's stream, no mention
            // pings. indexAsync sees the held state and pulls the stale document
            // instead of refreshing it. The counters stay as they are: the answer
            // was already counted, and a few seconds of review should not make
            // the question's answerCount flicker down and back up.
            log.info("[QNA] answer {} edit re-entered moderation ({})",
                    answerId, answer.getModerationStatus());
            answerSearch.indexAsync(answer);
            return mapper.toAnswerResponse(answer);
        }

        if (answer.getPublishedAt() == null) {
            // Held from its create and released by this edit: it needs the
            // first-publication block (counters, event, mentions), not an
            // "edited" broadcast for a row nobody has ever seen.
            publishAnswer(answer);
            return mapper.toAnswerResponse(answer);
        }

        User actor = answer.getAuthor();
        realtime.broadcast(QnaRealtimeEvent.builder()
                .eventType(QnaRealtimeEventType.ANSWER_EDITED)
                .questionId(question.getId())
                .actorId(requesterId)
                .actorUsername(actor != null ? actor.getUsername() : null)
                .actorAvatarUrl(actor != null ? actor.getProfileImage() : null)
                .answerId(answer.getId())
                .parentAnswerId(answer.getParentAnswerId())
                .answer(answerEventDto(answer))
                .body(answer.getBody())
                .build());

        // Notify newly @-mentioned users introduced by this answer edit.
        mentionService.scanAndPublishDelta(
                previousBody,
                answer.getBody(),
                MentionSource.QUESTION_ANSWER,
                answer.getId(),
                question.getId(),
                requesterId,
                actor != null ? actor.getUsername() : null);

        answerSearch.indexAsync(answer);

        return mapper.toAnswerResponse(answer);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<QuestionAnswerResponse> getAnswers(UUID questionId, Pageable pageable) {
        return getAnswers(questionId, null, pageable);
    }

    /**
     * Restriction-aware top-level answer listing. The viewer's own and the
     * question author's view always include every answer; everyone else has
     * answers from restricted authors filtered out.
     *
     * <p>Single SQL with EntityGraph fetch on author + parent, plus one batch
     * lookup of {@code myReaction} for the page — no N+1 round trips.</p>
     */
    @Override
    @Transactional(readOnly = true)
    public Page<QuestionAnswerResponse> getAnswers(UUID questionId, UUID requesterId, Pageable pageable) {
        return getAnswers(questionId, requesterId, pageable, "oldest");   // legacy callers keep the old order
    }

    @Override
    @Transactional(readOnly = true)
    public Page<QuestionAnswerResponse> getAnswers(UUID questionId, UUID requesterId, Pageable pageable, String sort) {
        findQuestionOrThrow(questionId);
        List<UUID> blocked = requesterId == null ? null : socialGuard.findRelatedBlockedIds(requesterId);
        if (blocked != null && blocked.isEmpty()) blocked = null;
        Page<QuestionAnswer> page = answerRepository.findVisibleTopLevelAnswers(
                questionId, requesterId, blocked, pageable, sort);
        // replyCount comes from the denormalised column on the entity now —
        // no extra GROUP-BY query per page.
        Map<UUID, AnswerReactionType> mine = batchMyReactions(page.getContent(), requesterId);
        return page.map(a -> mapper.toAnswerResponse(
                a, mine.get(a.getId()), a.getReplyCount()));
    }

    @Override
    @Transactional(readOnly = true)
    public Page<QuestionAnswerResponse> getReanswers(UUID questionId, UUID answerId, Pageable pageable) {
        return getReanswers(questionId, answerId, null, pageable);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<QuestionAnswerResponse> getReanswers(UUID questionId, UUID answerId,
                                                     UUID requesterId, Pageable pageable) {
        findQuestionOrThrow(questionId);
        QuestionAnswer parent = answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(answerId, questionId)
                .orElseThrow(() -> new ResourceNotFoundException("Answer", "id", answerId));
        List<UUID> blocked = requesterId == null ? null : socialGuard.findRelatedBlockedIds(requesterId);
        if (blocked != null && blocked.isEmpty()) blocked = null;
        Page<QuestionAnswer> page = answerRepository.findVisibleReanswers(
                parent.getId(), requesterId, blocked, pageable);
        Map<UUID, AnswerReactionType> mine = batchMyReactions(page.getContent(), requesterId);
        return page.map(a -> mapper.toAnswerResponse(a, mine.get(a.getId()), 0L));
    }

    /**
     * The question's creation instant (UTC), used as the Cassandra tag-feed
     * clustering key. Falls back to now if the audit timestamp isn't populated.
     */
    private static java.time.Instant tagInstant(Question question) {
        return question.getCreatedAt() != null
                ? question.getCreatedAt().toInstant(java.time.ZoneOffset.UTC)
                : java.time.Instant.now();
    }

    /**
     * Hard-delete a question and every dependent row. Runs in a single
     * transaction so a partial cascade can never leave the question gone but
     * its answers / reactions / saves orphaned.
     *
     * <p>Cleanup order:
     * <ol>
     *   <li>S3 objects (answer attachments, answer media/voice, source files)
     *       — collected before the rows are dropped</li>
     *   <li>Postgres children — answer reactions, best-answer votes, saves,
     *       views, then answer attachments / sources, then answers, then the
     *       question itself (FK ordering)</li>
     *   <li>Best-effort external cleanup — Elasticsearch, content tags,
     *       notifications, RabbitMQ event, realtime broadcast</li>
     * </ol>
     */
    @Override
    @Transactional
    public void closeQuestion(UUID questionId, UUID requesterId, String reason) {
        closeQuestionInternal(questionId, requesterId, reason, false);
    }

    @Override
    @Transactional
    public void moderateCloseQuestion(UUID questionId, UUID adminId, String reason) {
        requireAdminUser(adminId);
        closeQuestionInternal(questionId, adminId, reason, true);
    }

    private void closeQuestionInternal(UUID questionId, UUID requesterId, String reason, boolean moderation) {
        Question question = findQuestionOrThrow(questionId);
        if (!moderation && !canManageQuestion(question, requesterId)) {
            throw new ForbiddenException(QnaMessages.CLOSE_QUESTION_FORBIDDEN_MSG);
        }
        question.setStatus(QuestionStatus.CLOSED);
        question.audit(AuditAction.UPDATE, reason == null || reason.isBlank()
                ? "Question closed" : "Question closed: " + reason);
        questionRepository.save(question);
        qnaSearch.indexAsync(question);
    }

    @Override
    @Transactional
    public void reopenQuestion(UUID questionId, UUID requesterId) {
        reopenQuestionInternal(questionId, requesterId, false);
    }

    @Override
    @Transactional
    public void moderateReopenQuestion(UUID questionId, UUID adminId) {
        requireAdminUser(adminId);
        reopenQuestionInternal(questionId, adminId, true);
    }

    private void reopenQuestionInternal(UUID questionId, UUID requesterId, boolean moderation) {
        Question question = findQuestionOrThrow(questionId);
        if (!moderation && !canManageQuestion(question, requesterId)) {
            throw new ForbiddenException(QnaMessages.REOPEN_QUESTION_FORBIDDEN_MSG);
        }
        // Same revert rule the delete-answer path uses: answered questions
        // reopen to ANSWERED, empty ones to OPEN.
        question.setStatus(question.getAnswerCount() != null && question.getAnswerCount() > 0
                ? QuestionStatus.ANSWERED : QuestionStatus.OPEN);
        question.audit(AuditAction.UPDATE, "Question reopened");
        questionRepository.save(question);
        qnaSearch.indexAsync(question);
    }

    @Override
    @Transactional
    public void archiveQuestion(UUID questionId, UUID requesterId) {
        archiveQuestionInternal(questionId, requesterId, false);
    }

    @Override
    @Transactional
    public void moderateArchiveQuestion(UUID questionId, UUID adminId) {
        requireAdminUser(adminId);
        archiveQuestionInternal(questionId, adminId, true);
    }

    private void archiveQuestionInternal(UUID questionId, UUID requesterId, boolean moderation) {
        Question question = findQuestionOrThrow(questionId);
        if (!moderation && !canManageQuestion(question, requesterId)) {
            throw new ForbiddenException(QnaMessages.ARCHIVE_QUESTION_FORBIDDEN_MSG);
        }
        question.setStatus(QuestionStatus.ARCHIVED);
        question.audit(AuditAction.UPDATE, "Question archived");
        questionRepository.save(question);
        qnaSearch.indexAsync(question);
    }

    @Override
    @Transactional
    public void deleteQuestion(UUID questionId, UUID requesterId) {
        deleteQuestionInternal(questionId, requesterId, false);
    }

    @Override
    @Transactional
    public void moderateDeleteQuestion(UUID questionId, UUID adminId) {
        requireAdminUser(adminId);
        deleteQuestionInternal(questionId, adminId, true);
    }

    private void deleteQuestionInternal(UUID questionId, UUID requesterId, boolean moderation) {
        Question question = findQuestionOrThrow(questionId);
        if (!moderation && !canManageQuestion(question, requesterId)) {
            throw new ForbiddenException(QnaMessages.DELETE_OWN_QUESTION_MSG);
        }

        // ── S3 cleanup (best-effort, before the rows go) ──────────────────
        try {
            List<String> attachmentKeys = attachmentRepository.findS3KeysByQuestionId(questionId);
            attachmentKeys.stream().filter(java.util.Objects::nonNull).forEach(this::safeS3Delete);
            List<String> sourceKeys = sourceRepository.findS3KeysByQuestionId(questionId);
            sourceKeys.stream().filter(java.util.Objects::nonNull).forEach(this::safeS3Delete);
            for (Object[] row : answerRepository.findMediaKeysByQuestionId(questionId)) {
                for (Object key : row) {
                    if (key instanceof String s && !s.isBlank()) safeS3Delete(s);
                }
            }
        } catch (Exception e) {
            log.warn("[QNA] pre-delete S3 sweep partially failed for question {}: {}", questionId, e.getMessage());
        }

        // ── Postgres cascade ──────────────────────────────────────────────
        // FK-safe order: reactions reference answers; attachments and sources
        // also reference answers; saves and views reference the question itself.
        reactionRepository.deleteAllByQuestionId(questionId);
        attachmentRepository.deleteAllByQuestionId(questionId);
        sourceRepository.deleteAllByQuestionId(questionId);
        saveRepository.deleteAllByQuestionId(questionId);
        questionViewRepository.deleteAllByQuestionId(questionId);
        // Answers next — parent-self FK (parent_answer_id) means we have to
        // null those out or delete in reverse insert order; simpler: clear
        // the parent ref in bulk before dropping the rows.
        answerRepository.clearParentsByQuestionId(questionId);
        answerRepository.deleteAllByQuestionId(questionId);

        questionRepository.deleteTags(questionId);
        questionRepository.delete(question);

        // ── Best-effort external cleanup (post-Postgres) ─────────────────
        try { qnaSearch.deleteAsync(question.getId()); }
        catch (Exception e) { log.warn("[QNA] ES delete failed for {}: {}", questionId, e.getMessage()); }

        try { answerSearch.deleteByQuestionAsync(question.getId()); }
        catch (Exception e) { log.warn("[QNA] ES answer purge failed for {}: {}", questionId, e.getMessage()); }

        try { contentTagService.untag(question.getId()); }
        catch (Exception e) { log.warn("[QNA] tag untag failed for {}: {}", questionId, e.getMessage()); }

        try { notificationRepository.deleteAllByResourceId(questionId); }
        catch (Exception e) { log.warn("[QNA] notification cleanup failed for {}: {}", questionId, e.getMessage()); }

        try { eventPublisher.publishQuestionDeleted(question.getId(), requesterId); }
        catch (Exception e) { log.warn("[QNA] event publish failed for {}: {}", questionId, e.getMessage()); }

        try {
            User author = question.getAuthor();
            realtime.broadcast(QnaRealtimeEvent.builder()
                    .eventType(QnaRealtimeEventType.QUESTION_DELETED)
                    .questionId(question.getId())
                    .actorId(requesterId)
                    .actorUsername(author.getUsername())
                    .actorAvatarUrl(author.getProfileImage())
                    .build());
        } catch (Exception e) {
            log.warn("[QNA] realtime broadcast failed for {}: {}", questionId, e.getMessage());
        }

        log.info("Question hard-deleted with cascade: {}", questionId);
    }

    private void safeS3Delete(String key) {
        if (key == null || key.isBlank()) return;
        // Pipeline keys (media/{assetId}/…) remove the whole asset; legacy keys
        // delete the single object as before.
        try { mediaIngest.deleteByStorageKey(key); }
        catch (Exception e) { log.warn("[QNA] media delete failed for {}: {}", key, e.getMessage()); }
    }

    @Override
    @Transactional
    public void deleteAnswer(UUID questionId, UUID answerId, UUID requesterId) {
        deleteAnswerInternal(questionId, answerId, requesterId, false);
    }

    @Override
    @Transactional
    public void moderateDeleteAnswer(UUID questionId, UUID answerId, UUID adminId) {
        requireAdminUser(adminId);
        deleteAnswerInternal(questionId, answerId, adminId, true);
    }

    private void deleteAnswerInternal(UUID questionId, UUID answerId, UUID requesterId, boolean moderation) {
        Question question = findQuestionOrThrow(questionId);
        QuestionAnswer answer = answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(answerId, questionId)
                .orElseThrow(() -> new ResourceNotFoundException("Answer", "id", answerId));

        if (!moderation && !canRemoveAnswer(question, answer, requesterId)) {
            throw new ForbiddenException(QnaMessages.DELETE_OWN_ANSWER_MSG);
        }

        // Counter cleanup — purge dependent rows BEFORE the soft-delete flips
        // visibility, so denormalised counts on the answer (and aggregate
        // counts on the question) settle back to clean baselines.
        reactionRepository.deleteAllByAnswerId(answer.getId());
        answer.setReactionCount(0L);

        answer.setDeletedAt(LocalDateTime.now());
        answer.audit(AuditAction.DELETE, "Deleted answer");
        answerRepository.save(answer);

        UUID parentId = answer.getParentAnswerId();

        eventPublisher.publishAnswerDeleted(question.getId(), answer.getId(), parentId, requesterId);

        // Counters only ever moved for an answer that was actually published, so
        // deleting one still held in moderation must not move them back — that
        // would drive the question's answerCount below its real number.
        boolean wasCounted = answer.getPublishedAt() != null || answer.getModerationStatus() == null;

        // Reanswers don't count toward the question's answerCount, so only adjust for top-level deletions.
        if (wasCounted && answer.getParentAnswerId() == null) {
            // Atomic clamp-at-zero — entity setter + save was racy under concurrent deletes.
            questionRepository.adjustAnswerCount(question.getId(), -1);
            refresh(question);
            long remainingAnswers = question.getAnswerCount();
            if (remainingAnswers == 0 && question.getStatus() == ak.dev.nibras.app.qna.enums.QuestionStatus.ANSWERED) {
                question.setStatus(ak.dev.nibras.app.qna.enums.QuestionStatus.OPEN);
                questionRepository.save(question);
            }
            counterCache.set(ak.dev.nibras.app.common.cache.CounterCache.Kind.QUESTION,
                    question.getId(), ak.dev.nibras.app.common.cache.CounterCache.F_ANSWERS,
                    remainingAnswers);
        } else if (wasCounted) {
            // Reanswer deletion drops the parent's denormalised counter.
            answerRepository.updateReplyCount(parentId, -1);
            counterCache.set(ak.dev.nibras.app.common.cache.CounterCache.Kind.ANSWER,
                    parentId, ak.dev.nibras.app.common.cache.CounterCache.F_REPLIES,
                    answerRepository.findById(parentId).map(QuestionAnswer::getReplyCount).orElse(0L));
        }

        Long parentReplyCount = parentId != null
                ? answerRepository.findById(parentId)
                        .map(QuestionAnswer::getReplyCount).orElse(null)
                : null;
        User actor = userRepository.findById(requesterId).orElse(null);
        realtime.broadcast(QnaRealtimeEvent.builder()
                .eventType(QnaRealtimeEventType.ANSWER_DELETED)
                .questionId(question.getId())
                .actorId(requesterId)
                .actorUsername(actor != null ? actor.getUsername() : null)
                .actorAvatarUrl(actor != null ? actor.getProfileImage() : null)
                .answerId(answer.getId())
                .parentAnswerId(parentId)
                .answer(answerEventDto(answer))
                .questionAnswerCount(question.getAnswerCount())
                .answerReplyCount(parentReplyCount)
                .build());

        answerSearch.deleteAsync(answer.getId());
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  ANSWER CONTROLS
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @Transactional
    public QuestionResponse lockAnswers(UUID questionId, UUID requesterId) {
        Question question = findQuestionOrThrow(questionId);
        if (!canManageQuestion(question, requesterId)) {
            throw new ForbiddenException(QnaMessages.LOCK_ANSWERS_AUTHOR_ONLY_MSG);
        }
        question.setAnswersLocked(true);
        question.audit(AuditAction.UPDATE, "Answers locked");
        question = questionRepository.save(question);

        broadcastQuestionLifecycle(question, requesterId, QnaRealtimeEventType.QUESTION_LOCKED);
        return mapper.toQuestionResponse(question);
    }

    @Override
    @Transactional
    public QuestionResponse unlockAnswers(UUID questionId, UUID requesterId) {
        Question question = findQuestionOrThrow(questionId);
        if (!canManageQuestion(question, requesterId)) {
            throw new ForbiddenException(QnaMessages.UNLOCK_ANSWERS_AUTHOR_ONLY_MSG);
        }
        question.setAnswersLocked(false);
        question.audit(AuditAction.UPDATE, "Answers unlocked");
        question = questionRepository.save(question);

        broadcastQuestionLifecycle(question, requesterId, QnaRealtimeEventType.QUESTION_UNLOCKED);
        return mapper.toQuestionResponse(question);
    }

    @Override
    @Transactional
    public QuestionResponse setAnswerLimit(UUID questionId, Integer maxAnswers, UUID requesterId) {
        Question question = findQuestionOrThrow(questionId);
        if (!canManageQuestion(question, requesterId)) {
            throw new ForbiddenException(QnaMessages.ANSWER_LIMIT_AUTHOR_ONLY_MSG);
        }
        question.setMaxAnswers(maxAnswers != null && maxAnswers <= 0 ? null : maxAnswers);
        question.audit(AuditAction.UPDATE, "Answer limit set to " + (maxAnswers == null ? "unlimited" : maxAnswers));
        question = questionRepository.save(question);
        return mapper.toQuestionResponse(question);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  ATTACHMENTS (upload files to answer)
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @Transactional
    public AnswerAttachmentResponse uploadAttachment(UUID questionId, UUID answerId, MultipartFile file,
                                                      String caption, Integer displayOrder, UUID requesterId) {
        Question question = findQuestionOrThrow(questionId);
        QuestionAnswer answer = answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(answerId, questionId)
                .orElseThrow(() -> new ResourceNotFoundException("Answer", "id", answerId));

        if (!canEditAnswer(answer, requesterId)) {
            throw new ForbiddenException(QnaMessages.ATTACHMENT_UPLOAD_OWN_ANSWER_MSG);
        }

        moderateAnnotation(answerId, requesterId, "attachment_caption", caption, null, null);

        String prefix = "qna/" + questionId + "/answers/" + answerId + "/attachments";
        var ingest = mediaIngest.ingest(file,
                ak.dev.nibras.app.media.enums.MediaSurface.QNA_ATTACHMENT, requesterId, prefix);

        String mimeType = file.getContentType() != null ? file.getContentType() : "application/octet-stream";
        MediaType mediaType = resolveMediaType(mimeType);

        AnswerAttachment attachment = AnswerAttachment.builder()
                .answerId(answer.getId())
                .fileUrl(ingest.url())
                .s3Key(ingest.storageKey())
                .thumbnailUrl(ingest.thumbnailUrl())
                .mediaAssetId(ingest.assetId())
                .originalFileName(file.getOriginalFilename())
                .mimeType(mimeType)
                .mediaType(mediaType)
                .fileSize(file.getSize())
                .displayOrder(displayOrder != null ? displayOrder : 0)
                .caption(caption)
                .build();

        attachment = attachmentRepository.save(attachment);
        holdPublishedAnswerForNewMedia(answer, ingest.assetId(), ingest.storageKey(), ingest.url());
        return mapper.toAttachmentResponse(attachment);
    }

    /**
     * BF3 (ENFORCE): a file attached to an answer that is ALREADY public holds the whole answer — like an edit that
     * re-entered moderation (PENDING; out of the search index; counters untouched) — until every new file is approved.
     * The release goes through {@code QnaAnswerModerationApplier} → {@code publishAnswerSideEffects}, which treats an
     * answer with a publication stamp as an edit (ANSWER_EDITED, re-index), never as a second first publication.
     *
     * @return whether the answer was held
     */
    boolean holdPublishedAnswerForNewMedia(QuestionAnswer answer, Object... refs) {
        if (answer == null || answer.getPublishedAt() == null || answer.isModerationHeld() || !contentMediaGate.enforcing()) return false;
        java.util.List<UUID> waiting = contentMediaGate.unapproved(java.util.Arrays.asList(refs));
        if (waiting.isEmpty()) return false;
        answer.setModerationStatus(ak.dev.nibras.app.moderation.enums.ModerationStatus.PENDING);
        answer.setModerationDecidedAt(LocalDateTime.now());
        answerRepository.save(answer);
        answerSearch.indexAsync(answer);                      // held → the stale document is pulled
        contentMediaGate.registerWaits(ModeratedEntityType.QNA_ANSWER, answer.getId(), waiting);
        log.info("[QNA] published answer {} held until {} newly attached file(s) are approved", answer.getId(), waiting.size());
        return true;
    }

    @Override
    @Transactional(readOnly = true)
    public List<AnswerAttachmentResponse> getAttachments(UUID questionId, UUID answerId) {
        findQuestionOrThrow(questionId);
        return attachmentRepository.findByAnswerIdOrderByDisplayOrderAsc(answerId).stream()
                .map(mapper::toAttachmentResponse)
                .toList();
    }

    @Override
    @Transactional
    public AnswerAttachmentResponse updateAttachment(UUID questionId, UUID answerId, UUID attachmentId,
                                                      UpdateAnswerAttachmentRequest request, UUID requesterId) {
        Question question = findQuestionOrThrow(questionId);
        QuestionAnswer answer = answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(answerId, questionId)
                .orElseThrow(() -> new ResourceNotFoundException("Answer", "id", answerId));

        if (!canEditAnswer(answer, requesterId)) {
            throw new ForbiddenException(QnaMessages.ATTACHMENT_EDIT_OWN_ANSWER_MSG);
        }

        AnswerAttachment attachment = attachmentRepository.findById(attachmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Attachment", "id", attachmentId));

        if (!attachment.getAnswerId().equals(answerId)) {
            throw new BadRequestException(QnaMessages.ATTACHMENT_MISMATCH_MSG, QnaMessages.ATTACHMENT_MISMATCH);
        }

        moderateAnnotation(answerId, requesterId, "attachment_caption", request.getCaption(), null, null);

        if (request.getCaption() != null) {
            attachment.setCaption(request.getCaption().isBlank() ? null : request.getCaption().trim());
        }
        if (request.getDisplayOrder() != null) {
            attachment.setDisplayOrder(request.getDisplayOrder());
        }

        attachment.audit(AuditAction.UPDATE, "Attachment metadata updated");
        attachment = attachmentRepository.save(attachment);
        return mapper.toAttachmentResponse(attachment);
    }

    @Override
    @Transactional
    public void deleteAttachment(UUID questionId, UUID answerId, UUID attachmentId, UUID requesterId) {
        Question question = findQuestionOrThrow(questionId);
        QuestionAnswer answer = answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(answerId, questionId)
                .orElseThrow(() -> new ResourceNotFoundException("Answer", "id", answerId));

        if (!canEditAnswer(answer, requesterId)) {
            throw new ForbiddenException(QnaMessages.ATTACHMENT_DELETE_OWN_ANSWER_MSG);
        }

        AnswerAttachment attachment = attachmentRepository.findById(attachmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Attachment", "id", attachmentId));

        if (!attachment.getAnswerId().equals(answerId)) {
            throw new BadRequestException(QnaMessages.ATTACHMENT_MISMATCH_MSG, QnaMessages.ATTACHMENT_MISMATCH);
        }

        safeS3Delete(attachment.getS3Key());
        attachmentRepository.delete(attachment);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  SOURCES / REFERENCES
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @Transactional
    public AnswerSourceResponse addSource(UUID questionId, UUID answerId,
                                           CreateAnswerSourceRequest request, UUID requesterId) {
        Question question = findQuestionOrThrow(questionId);
        QuestionAnswer answer = answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(answerId, questionId)
                .orElseThrow(() -> new ResourceNotFoundException("Answer", "id", answerId));

        if (!canEditAnswer(answer, requesterId)) {
            throw new ForbiddenException(QnaMessages.SOURCE_ADD_OWN_ANSWER_MSG);
        }

        moderateAnnotation(answerId, requesterId, "source_title", request.getTitle(),
                "source_citation", request.getCitationText());

        int nextOrder = answer.getSources() != null ? answer.getSources().size() : 0;

        AnswerSource source = AnswerSource.builder()
                .answerId(answer.getId())
                .sourceType(request.getSourceType())
                .title(request.getTitle().trim())
                .citationText(request.getCitationText() != null ? request.getCitationText().trim() : null)
                .url(request.getUrl())
                .isbn(request.getIsbn())
                .displayOrder(nextOrder)
                .build();

        source = sourceRepository.save(source);
        return mapper.toSourceResponse(source);
    }

    @Override
    @Transactional
    public AnswerSourceResponse uploadSourceFile(UUID questionId, UUID answerId, UUID sourceId,
                                                 MultipartFile file, UUID requesterId) {
        if (file == null || file.isEmpty()) {
            throw new BadRequestException(QnaMessages.MISSING_FILE_MSG, QnaMessages.MISSING_FILE);
        }
        Question question = findQuestionOrThrow(questionId);
        QuestionAnswer answer = answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(answerId, questionId)
                .orElseThrow(() -> new ResourceNotFoundException("Answer", "id", answerId));
        if (!canEditAnswer(answer, requesterId)) {
            throw new ForbiddenException(QnaMessages.SOURCE_FILE_OWN_ANSWER_MSG);
        }
        AnswerSource source = sourceRepository.findById(sourceId)
                .orElseThrow(() -> new ResourceNotFoundException("Source", "id", sourceId));
        if (source.getAnswerId() == null || !source.getAnswerId().equals(answerId)) {
            throw new BadRequestException(QnaMessages.SOURCE_MISMATCH_MSG, QnaMessages.SOURCE_MISMATCH);
        }

        // Replace any previously-uploaded file for this source.
        if (source.getS3Key() != null) {
            try { mediaIngest.deleteByStorageKey(source.getS3Key()); }
            catch (Exception e) { log.warn("[QNA] old source file delete failed: {}", e.getMessage()); }
        }

        String prefix = "qna/" + questionId + "/answers/" + answerId + "/sources";
        var ingest = mediaIngest.ingest(file,
                ak.dev.nibras.app.media.enums.MediaSurface.DOCUMENT, requesterId, prefix);
        source.setS3Key(ingest.storageKey());
        source.setFileUrl(ingest.url());
        source.setOriginalFileName(file.getOriginalFilename());
        source.setMimeType(file.getContentType());
        source.setFileSize(file.getSize());
        source.setSourceType(ak.dev.nibras.app.research.enums.SourceType.MEDIA_FILE);

        source = sourceRepository.save(source);
        holdPublishedAnswerForNewMedia(answer, ingest.assetId(), ingest.storageKey(), ingest.url());
        return mapper.toSourceResponse(source);
    }

    @Override
    @Transactional
    public AnswerSourceResponse updateSource(UUID questionId, UUID answerId, UUID sourceId,
                                              UpdateAnswerSourceRequest request, UUID requesterId) {
        Question question = findQuestionOrThrow(questionId);
        QuestionAnswer answer = answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(answerId, questionId)
                .orElseThrow(() -> new ResourceNotFoundException("Answer", "id", answerId));

        if (!canEditAnswer(answer, requesterId)) {
            throw new ForbiddenException(QnaMessages.SOURCE_EDIT_OWN_ANSWER_MSG);
        }

        AnswerSource source = sourceRepository.findById(sourceId)
                .orElseThrow(() -> new ResourceNotFoundException("Source", "id", sourceId));

        if (!source.getAnswerId().equals(answerId)) {
            throw new BadRequestException(QnaMessages.SOURCE_MISMATCH_MSG, QnaMessages.SOURCE_MISMATCH);
        }

        moderateAnnotation(answerId, requesterId, "source_title", request.getTitle(),
                "source_citation", request.getCitationText());

        if (request.getSourceType() != null) source.setSourceType(request.getSourceType());
        if (request.getTitle() != null) {
            if (request.getTitle().isBlank()) {
                throw new BadRequestException(QnaMessages.EMPTY_TITLE_SOURCE_MSG, QnaMessages.EMPTY_TITLE);
            }
            source.setTitle(request.getTitle().trim());
        }
        if (request.getCitationText() != null) {
            source.setCitationText(request.getCitationText().isBlank() ? null : request.getCitationText().trim());
        }
        if (request.getUrl() != null) source.setUrl(request.getUrl().isBlank() ? null : request.getUrl().trim());
        if (request.getIsbn() != null) source.setIsbn(request.getIsbn().isBlank() ? null : request.getIsbn().trim());
        if (request.getDisplayOrder() != null) source.setDisplayOrder(request.getDisplayOrder());

        source.audit(AuditAction.UPDATE, "Source updated");
        source = sourceRepository.save(source);
        return mapper.toSourceResponse(source);
    }

    @Override
    @Transactional(readOnly = true)
    public List<AnswerSourceResponse> getSources(UUID questionId, UUID answerId) {
        findQuestionOrThrow(questionId);
        return sourceRepository.findByAnswerIdOrderByDisplayOrderAsc(answerId).stream()
                .map(mapper::toSourceResponse)
                .toList();
    }

    @Override
    @Transactional
    public void deleteSource(UUID questionId, UUID answerId, UUID sourceId, UUID requesterId) {
        Question question = findQuestionOrThrow(questionId);
        QuestionAnswer answer = answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(answerId, questionId)
                .orElseThrow(() -> new ResourceNotFoundException("Answer", "id", answerId));

        if (!canEditAnswer(answer, requesterId)) {
            throw new ForbiddenException(QnaMessages.SOURCE_DELETE_OWN_ANSWER_MSG);
        }

        AnswerSource source = sourceRepository.findById(sourceId)
                .orElseThrow(() -> new ResourceNotFoundException("Source", "id", sourceId));

        if (!source.getAnswerId().equals(answerId)) {
            throw new BadRequestException(QnaMessages.SOURCE_MISMATCH_MSG, QnaMessages.SOURCE_MISMATCH);
        }

        // If the source has an uploaded file, delete it from storage
        safeS3Delete(source.getS3Key());

        sourceRepository.delete(source);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  REACTIONS (apply to top-level answers AND reanswers)
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @Transactional
    public QuestionAnswerResponse reactToAnswer(UUID questionId, UUID answerId,
                                                 ReactToAnswerRequest request, UUID requesterId) {
        rateLimiter.checkReaction(requesterId);
        Question question = findQuestionOrThrow(questionId);
        QuestionAnswer answer = answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(answerId, questionId)
                .orElseThrow(() -> new ResourceNotFoundException("Answer", "id", answerId));
        requireReactable(answer);

        // Block guards — refuse to react across any block edge with either the
        // answer author or the question author.
        socialGuard.requireNotBlockedBetween(
                requesterId, answer.getAuthor().getId(), QnaMessages.ANSWER_REACTION_BLOCKED_RELATIONSHIP);
        socialGuard.requireNotBlockedBetween(
                requesterId, question.getAuthor().getId(), QnaMessages.ANSWER_REACTION_BLOCKED_RELATIONSHIP);

        User user = userRepository.findById(requesterId)
                .orElseThrow(() -> new ResourceNotFoundException("User", "id", requesterId));

        // Re-react is a no-op at the DB layer; still emit the authoritative
        // count on the question's stream so an SSE-driven UI can reconcile
        // its optimistic bump against the real number.
        if (reactionRepository.findByAnswerIdAndUserId(answerId, requesterId).isPresent()) {
            // Refresh from DB (not cache) so the broadcast carries the real
            // current count — otherwise a stale cache value would leak into
            // the SSE stream and visibly desync the UI on the next click.
            refresh(answer);
            long current = answer.getReactionCount() == null ? 0L : answer.getReactionCount();
            counterCache.set(ak.dev.nibras.app.common.cache.CounterCache.Kind.ANSWER, answerId,
                    ak.dev.nibras.app.common.cache.CounterCache.F_REACTIONS, current);
            realtime.broadcast(QnaRealtimeEvent.builder()
                    .eventType(QnaRealtimeEventType.ANSWER_REACTION_ADDED)
                    .questionId(question.getId())
                    .actorId(requesterId)
                    .actorUsername(user.getUsername())
                    .actorAvatarUrl(user.getProfileImage())
                    .answerId(answer.getId())
                    .parentAnswerId(answer.getParentAnswerId())
                    .answer(answerEventDto(answer))
                    .reactionType(AnswerReactionType.LIKE.name())
                    .answerReactionCount(current)
                    .build());
            return mapper.toAnswerResponse(answer, AnswerReactionType.LIKE, null);
        }

        AnswerReaction reaction = AnswerReaction.builder()
                .id(new AnswerReactionId(answerId, requesterId))
                .reactionType(AnswerReactionType.LIKE)
                .build();
        reactionRepository.insert(reaction);
        // Atomic SQL update — entity setter + save was racy under concurrent
        // reactions and let the counter drift below the actual reaction-row count.
        answerRepository.updateReactionCount(answerId, 1);
        refresh(answer);
        counterCache.set(ak.dev.nibras.app.common.cache.CounterCache.Kind.ANSWER, answerId,
                ak.dev.nibras.app.common.cache.CounterCache.F_REACTIONS, answer.getReactionCount());

        // Notification + activity recording.
        eventPublisher.publishAnswerReacted(question, answer, user, AnswerReactionType.LIKE.name());
        userActivityService.recordQnaAnswerReaction(
                requesterId, question.getId(), answer.getId(), AnswerReactionType.LIKE);

        // Realtime — broadcast on the question's stream so every viewer sees
        // the count change live.
        realtime.broadcast(QnaRealtimeEvent.builder()
                .eventType(QnaRealtimeEventType.ANSWER_REACTION_ADDED)
                .questionId(question.getId())
                .actorId(requesterId)
                .actorUsername(user.getUsername())
                .actorAvatarUrl(user.getProfileImage())
                .answerId(answer.getId())
                .parentAnswerId(answer.getParentAnswerId())
                .answer(answerEventDto(answer))
                .reactionType(AnswerReactionType.LIKE.name())
                .answerReactionCount(answer.getReactionCount())
                .build());

        return mapper.toAnswerResponse(answer, AnswerReactionType.LIKE, null);
    }

    @Override
    @Transactional
    public QuestionAnswerResponse removeAnswerReaction(UUID questionId, UUID answerId, UUID requesterId) {
        Question question = findQuestionOrThrow(questionId);
        QuestionAnswer answer = answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(answerId, questionId)
                .orElseThrow(() -> new ResourceNotFoundException("Answer", "id", answerId));
        requireReactable(answer);

        var existing = reactionRepository.findByAnswerIdAndUserId(answerId, requesterId);
        User actor = userRepository.findById(requesterId).orElse(null);

        if (existing.isPresent()) {
            reactionRepository.delete(existing.get());
            // Atomic SQL update with clamp-at-zero — entity setter + save was racy.
            answerRepository.updateReactionCount(answerId, -1);
            refresh(answer);
            counterCache.set(ak.dev.nibras.app.common.cache.CounterCache.Kind.ANSWER, answerId,
                    ak.dev.nibras.app.common.cache.CounterCache.F_REACTIONS, answer.getReactionCount());

            eventPublisher.publishAnswerUnreacted(question.getId(), answer.getId(),
                    requesterId, AnswerReactionType.LIKE.name());

            realtime.broadcast(QnaRealtimeEvent.builder()
                    .eventType(QnaRealtimeEventType.ANSWER_REACTION_REMOVED)
                    .questionId(question.getId())
                    .actorId(requesterId)
                    .actorUsername(actor != null ? actor.getUsername() : null)
                    .actorAvatarUrl(actor != null ? actor.getProfileImage() : null)
                    .answerId(answer.getId())
                    .parentAnswerId(answer.getParentAnswerId())
                    .answer(answerEventDto(answer))
                    .answerReactionCount(answer.getReactionCount())
                    .build());
            return mapper.toAnswerResponse(answer, null, null);
        }
        // No row to remove — broadcast the authoritative count so a stale UI
        // that did a local -1 can reconcile against the DB (without this, a
        // double-click or out-of-sync state would visibly lose a like).
        refresh(answer);
        long current = answer.getReactionCount() == null ? 0L : answer.getReactionCount();
        counterCache.set(ak.dev.nibras.app.common.cache.CounterCache.Kind.ANSWER, answerId,
                ak.dev.nibras.app.common.cache.CounterCache.F_REACTIONS, current);
        realtime.broadcast(QnaRealtimeEvent.builder()
                .eventType(QnaRealtimeEventType.ANSWER_REACTION_REMOVED)
                .questionId(question.getId())
                .actorId(requesterId)
                .actorUsername(actor != null ? actor.getUsername() : null)
                .actorAvatarUrl(actor != null ? actor.getProfileImage() : null)
                .answerId(answer.getId())
                .parentAnswerId(answer.getParentAnswerId())
                .answer(answerEventDto(answer))
                .answerReactionCount(current)
                .build());
        return mapper.toAnswerResponse(answer, null, null);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  SAVES / BOOKMARKS
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @Transactional
    public QuestionResponse saveQuestion(UUID questionId, UUID userId, String collectionName) {
        rateLimiter.checkSocial(userId);
        Question question = findQuestionOrThrow(questionId);

        // Block guard — refuse to save across a block edge with the question author.
        socialGuard.requireNotBlockedBetween(
                userId, question.getAuthor().getId(), QnaMessages.QNA_SAVE_BLOCKED_RELATIONSHIP);

        User actor = userRepository.findById(userId).orElse(null);
        QuestionSaveId sid = new QuestionSaveId();
        sid.setQuestionId(questionId);
        sid.setUserId(userId);

        // Already saved — refresh from DB so the broadcast carries the truth,
        // write through the cache, and return the current state. Idempotent.
        if (saveRepository.existsById(sid)) {
            refresh(question);
            long current = question.getSaveCount() == null ? 0L : question.getSaveCount();
            counterCache.set(ak.dev.nibras.app.common.cache.CounterCache.Kind.QUESTION, questionId,
                    ak.dev.nibras.app.common.cache.CounterCache.F_SAVES, current);
            realtime.broadcast(QnaRealtimeEvent.builder()
                    .eventType(QnaRealtimeEventType.SAVE_COUNT_UPDATED)
                    .questionId(questionId)
                    .actorId(userId)
                    .actorUsername(actor != null ? actor.getUsername() : null)
                    .actorAvatarUrl(actor != null ? actor.getProfileImage() : null)
                    .questionSaveCount(current)
                    .build());
            return mapper.toQuestionResponse(question, true);
        }

        QuestionSave save = QuestionSave.builder()
                .id(sid)
                .collectionName(collectionName != null && !collectionName.isBlank()
                        ? collectionName.trim() : "Default")
                .build();
        saveRepository.insert(save);
        questionRepository.adjustSaveCount(questionId, 1);
        // The counter moved in the database, not on this object — refresh, then write through.
        refresh(question);
        counterCache.set(ak.dev.nibras.app.common.cache.CounterCache.Kind.QUESTION, questionId,
                ak.dev.nibras.app.common.cache.CounterCache.F_SAVES, question.getSaveCount());

        realtime.broadcast(QnaRealtimeEvent.builder()
                .eventType(QnaRealtimeEventType.SAVE_COUNT_UPDATED)
                .questionId(questionId)
                .actorId(userId)
                .actorUsername(actor != null ? actor.getUsername() : null)
                .actorAvatarUrl(actor != null ? actor.getProfileImage() : null)
                .questionSaveCount(question.getSaveCount())
                .build());

        // Activity feed: log the save on the saver's history (toggle ON only —
        // unsaves are intentionally not recorded so the feed doesn't churn).
        try {
            userActivityService.recordQnaQuestionSaved(userId, questionId);
        } catch (Exception e) {
            log.debug("[QNA] save activity record skipped: {}", e.getMessage());
        }

        return mapper.toQuestionResponse(question, true);
    }

    @Override
    @Transactional
    public QuestionResponse unsaveQuestion(UUID questionId, UUID userId) {
        Question question = findQuestionOrThrow(questionId);
        QuestionSaveId sid = new QuestionSaveId();
        sid.setQuestionId(questionId);
        sid.setUserId(userId);
        User actor = userRepository.findById(userId).orElse(null);

        if (saveRepository.existsById(sid)) {
            saveRepository.deleteById(sid);
            questionRepository.adjustSaveCount(questionId, -1);
            refresh(question);
            counterCache.set(ak.dev.nibras.app.common.cache.CounterCache.Kind.QUESTION, questionId,
                    ak.dev.nibras.app.common.cache.CounterCache.F_SAVES, question.getSaveCount());

            realtime.broadcast(QnaRealtimeEvent.builder()
                    .eventType(QnaRealtimeEventType.SAVE_COUNT_UPDATED)
                    .questionId(questionId)
                    .actorId(userId)
                    .actorUsername(actor != null ? actor.getUsername() : null)
                    .actorAvatarUrl(actor != null ? actor.getProfileImage() : null)
                    .questionSaveCount(question.getSaveCount())
                    .build());
            return mapper.toQuestionResponse(question, false);
        }
        // No row to remove — broadcast the authoritative count so a stale UI
        // doing an optimistic local -1 can reconcile against the DB.
        refresh(question);
        long current = question.getSaveCount() == null ? 0L : question.getSaveCount();
        counterCache.set(ak.dev.nibras.app.common.cache.CounterCache.Kind.QUESTION, questionId,
                ak.dev.nibras.app.common.cache.CounterCache.F_SAVES, current);
        realtime.broadcast(QnaRealtimeEvent.builder()
                .eventType(QnaRealtimeEventType.SAVE_COUNT_UPDATED)
                .questionId(questionId)
                .actorId(userId)
                .actorUsername(actor != null ? actor.getUsername() : null)
                .actorAvatarUrl(actor != null ? actor.getProfileImage() : null)
                .questionSaveCount(current)
                .build());
        return mapper.toQuestionResponse(question, false);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<QuestionResponse> getSavedQuestions(UUID userId, Pageable pageable) {
        return mapSavedQuestions(saveRepository.findVisibleByUserId(userId, pageable));
    }

    @Override
    @Transactional(readOnly = true)
    public Page<QuestionResponse> getSavedQuestionsByCollection(UUID userId, String collectionName,
                                                                Pageable pageable) {
        if (collectionName == null || collectionName.isBlank()) {
            throw new BadRequestException(QnaMessages.MISSING_COLLECTION_NAME_MSG, QnaMessages.MISSING_COLLECTION_NAME);
        }
        return mapSavedQuestions(saveRepository.findVisibleByUserIdAndCollectionName(
                        userId, collectionName.trim(), pageable));
    }

    @Override
    @Transactional(readOnly = true)
    public List<String> getSavedQuestionCollections(UUID userId) {
        return saveRepository.findDistinctCollectionNamesByUserId(userId);
    }

    @Override
    @Transactional
    public void renameSavedQuestionCollection(UUID userId, String oldName, String newName) {
        if (oldName == null || oldName.isBlank())
            throw new BadRequestException(QnaMessages.MISSING_OLD_NAME_MSG, QnaMessages.MISSING_OLD_NAME);
        if (newName == null || newName.isBlank())
            throw new BadRequestException(QnaMessages.MISSING_NEW_NAME_MSG, QnaMessages.MISSING_NEW_NAME);
        saveRepository.renameCollection(userId, oldName, newName.trim());
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  SHARE
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @Transactional(readOnly = true)
    public ShareLinkInfo previewShareLink(UUID questionId, String baseUrl) {
        Question q = findQuestionOrThrow(questionId);
        return buildShareLinkInfo(q, baseUrl, q.getShareCount());
    }

    @Override
    @Transactional
    public ShareLinkInfo recordShare(UUID questionId, UUID requesterId, String baseUrl) {
        Question q = findQuestionOrThrow(questionId);
        questionRepository.incrementShareCount(questionId);
        // Read fresh count without a refresh round-trip — the entity is
        // detached at this point, so just bump the in-memory value too.
        long fresh = (q.getShareCount() == null ? 0L : q.getShareCount()) + 1;

        realtime.broadcast(QnaRealtimeEvent.builder()
                .eventType(QnaRealtimeEventType.SHARE_COUNT_UPDATED)
                .questionId(questionId)
                .actorId(requesterId)
                .shareCount(fresh)
                .build());

        return buildShareLinkInfo(q, baseUrl, fresh);
    }

    private ShareLinkInfo buildShareLinkInfo(Question q, String baseUrl, long count) {
        String backendBase = (baseUrl == null || baseUrl.isBlank())
                ? "" : (baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl);
        String frontBase = frontendUrlResolver.resolve();
        if (frontBase == null || frontBase.isBlank()) frontBase = backendBase;
        String token = q.getId().toString();
        return new ShareLinkInfo(
                backendBase + "/q/" + token,
                frontBase + "/questions/" + token,
                token,
                count);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  PRIVATE HELPERS
    // ══════════════════════════════════════════════════════════════════════════

    private Question findQuestionOrThrow(UUID questionId) {
        return questionRepository.findByIdAndDeletedAtIsNull(questionId)
                .orElseThrow(() -> new ResourceNotFoundException("Question", "id", questionId));
    }

    /**
     * Question authoring: ANY member may ask (there are no scholar / researcher account types any more;
     * sanctions and rate limits are enforced elsewhere). Returns the loaded user.
     */
    private User findScholarOrThrow(UUID userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User", "id", userId));
    }

    /** Answer / re-answer authoring: any member may answer. Returns the loaded user. */
    private User findAnswerAuthorOrThrow(UUID userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User", "id", userId));
    }

    /** Question-level actions (edit, lock, close, reopen, archive, delete): the question's author only. */
    private boolean canManageQuestion(Question question, UUID requesterId) {
        return question.getAuthor() != null
                && ContentAccessPolicy.canEdit(requesterId, question.getAuthor().getId());
    }

    /** EDIT of an answer (text, attachments, sources): the answer's author only — not the question's author, not an ADMIN. */
    private boolean canEditAnswer(QuestionAnswer answer, UUID requesterId) {
        return answer.getAuthor() != null
                && ContentAccessPolicy.canEdit(requesterId, answer.getAuthor().getId());
    }

    /**
     * REMOVAL of an answer by a member: its author, or the author of the question it answers (a thread owner may
     * remove — never edit — replies in their own thread). A platform ADMIN removes content through the
     * moderation path ({@link #moderateDeleteAnswer}), with a reason.
     */
    private boolean canRemoveAnswer(Question question, QuestionAnswer answer, UUID requesterId) {
        return canEditAnswer(answer, requesterId)
                || (question.getAuthor() != null
                    && ContentAccessPolicy.isOwner(requesterId, question.getAuthor().getId()));
    }

    private static final long MAX_COVER_BYTES = 10L * 1024 * 1024;

    /**
     * QNA_V2 §4: a cover must be an image asset that belongs to the author, is usable (READY / PROCESSING) and is at most
     * 10 MiB as uploaded. Quarantine and optimization are handled at READ time (the cover simply stays hidden until the
     * moderation workflow approves it and a displayable variant exists), so a freshly uploaded cover can be attached at once.
     * Ids from the optimized-image pipeline (no media asset row) go through the post resolver for its precise errors.
     */
    private UUID validateCover(UUID mediaId, UUID ownerId) {
        if (mediaId == null) return null;
        var asset = coverAssets.findById(mediaId).orElse(null);
        if (asset != null) {
            if (!ownerId.equals(asset.getOwnerId())) {
                throw new BadRequestException(QnaMessages.COVER_MEDIA_NOT_FOUND_MSG.formatted(mediaId), QnaMessages.MEDIA_NOT_FOUND);
            }
            if (asset.getType() != ak.dev.nibras.app.media.enums.MediaAssetType.IMAGE) {
                throw new BadRequestException(QnaMessages.COVER_NOT_IMAGE_MSG, QnaMessages.COVER_NOT_IMAGE);
            }
            var st = asset.getStatus();
            if (st != ak.dev.nibras.app.media.enums.MediaStatus.READY && st != ak.dev.nibras.app.media.enums.MediaStatus.PROCESSING) {
                throw new BadRequestException(QnaMessages.COVER_MEDIA_NOT_READY_MSG.formatted(mediaId, st), QnaMessages.MEDIA_NOT_READY);
            }
            if (asset.getOriginalBytes() != null && asset.getOriginalBytes() > MAX_COVER_BYTES) {
                throw new BadRequestException(QnaMessages.COVER_TOO_LARGE_MSG, QnaMessages.COVER_TOO_LARGE);
            }
            return mediaId;
        }
        var resolved = coverResolver.resolve(ownerId, List.of(mediaId.toString()));   // MEDIA_NOT_FOUND / MEDIA_NOT_READY / pipeline hints
        if (resolved.types().isEmpty() || !"IMAGE".equals(resolved.types().get(0))) {
            throw new BadRequestException(QnaMessages.COVER_NOT_IMAGE_MSG, QnaMessages.COVER_NOT_IMAGE);
        }
        return mediaId;
    }

    /** QNA_V2 §3: a reply (a comment under an answer) carries no reactions; only top-level answers do. */
    private static void requireReactable(QuestionAnswer answer) {
        if (answer.getParentAnswerId() != null) {
            throw new ConflictException(QnaMessages.QNA_REPLY_REACTIONS_DISABLED_MSG, QnaMessages.QNA_REPLY_REACTIONS_DISABLED);
        }
    }

    private void requireAdminUser(UUID adminId) {
        User admin = userRepository.findById(adminId)
                .orElseThrow(() -> new ResourceNotFoundException("User", "id", adminId));
        ContentAccessPolicy.requireModerator(admin);
    }

    private void broadcastQuestionLifecycle(Question question, UUID actorId, QnaRealtimeEventType type) {
        User author = question.getAuthor();
        realtime.broadcast(QnaRealtimeEvent.builder()
                .eventType(type)
                .questionId(question.getId())
                .actorId(actorId)
                .actorUsername(author.getUsername())
                .actorAvatarUrl(author.getProfileImage())
                .build());
    }

    private void broadcastAnswerStatus(Question question, QuestionAnswer answer,
                                        UUID actorId, QnaRealtimeEventType type) {
        User actor = userRepository.findById(actorId).orElse(null);
        realtime.broadcast(QnaRealtimeEvent.builder()
                .eventType(type)
                .questionId(question.getId())
                .actorId(actorId)
                .actorUsername(actor != null ? actor.getUsername() : null)
                .actorAvatarUrl(actor != null ? actor.getProfileImage() : null)
                .answerId(answer.getId())
                .parentAnswerId(answer.getParentAnswerId())
                .answer(answerEventDto(answer))
                .build());
    }

    /**
     * Neutral-viewer answer DTO embedded in every answer-scoped realtime event
     * (A2/A3) so clients patch the row in place instead of refetching. Built
     * inside the surrounding transaction; {@code myReaction} is neutral and
     * {@code replyCount} uses the denormalized counter.
     */
    private QuestionAnswerResponse answerEventDto(QuestionAnswer answer) {
        return mapper.toAnswerResponse(answer, null, answer.getReplyCount());
    }

    /**
     * Single-query lookup of {@code (answerId → reactionType)} for the page —
     * avoids N round trips when the viewer wants {@code myReaction} per answer.
     */
    private Map<UUID, AnswerReactionType> batchMyReactions(List<QuestionAnswer> answers, UUID requesterId) {
        if (requesterId == null || answers == null || answers.isEmpty()) return Map.of();
        List<UUID> ids = answers.stream().map(QuestionAnswer::getId).toList();
        Map<UUID, AnswerReactionType> map = new HashMap<>();
        for (Object[] row : answerRepository.findMyReactionsForAnswers(requesterId, ids)) {
            map.put((UUID) row[0], AnswerReactionType.valueOf(String.valueOf(row[1])));
        }
        return map;
    }

    private static String joinForMention(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isBlank()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(p);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private MediaType resolveMediaType(String mimeType) {
        if (mimeType == null) return MediaType.OTHER;

        String lower = mimeType.toLowerCase();
        if (lower.startsWith("image/"))       return MediaType.IMAGE;
        if (lower.startsWith("video/"))       return MediaType.VIDEO;
        if (lower.startsWith("audio/"))       return MediaType.AUDIO;
        if (lower.equals("application/pdf"))  return MediaType.DOCUMENT;
        if (lower.contains("wordprocessingml") || lower.contains("msword"))
            return MediaType.DOCUMENT;
        if (lower.contains("presentationml") || lower.contains("powerpoint"))
            return MediaType.DOCUMENT;
        if (lower.contains("spreadsheetml") || lower.contains("excel") || lower.equals("text/csv"))
            return MediaType.SPREADSHEET;
        if (lower.equals("application/zip") || lower.contains("tar") || lower.contains("rar")
                || lower.contains("7z") || lower.contains("gzip"))
            return MediaType.ARCHIVE;
        return MediaType.OTHER;
    }

    // ── row access helpers ──────────────────────────────────────────────────

    /** The saved questions of a page, loaded in one batch (a save row only carries the question id). */
    private Page<QuestionResponse> mapSavedQuestions(Page<QuestionSave> page) {
        if (page.isEmpty()) return page.map(s -> null);
        Map<UUID, Question> questions = questionRepository
                .findAllById(page.getContent().stream().map(s -> s.getId().getQuestionId()).toList())
                .stream().collect(Collectors.toMap(Question::getId, q -> q));
        return page.map(s -> mapper.toQuestionResponse(
                questions.get(s.getId().getQuestionId()), true, s.getCreatedAt()));
    }

    /** The answer a reanswer hangs under, or {@code null} for a top-level answer. */
    private QuestionAnswer parentOf(QuestionAnswer answer) {
        return answer.getParentAnswerId() == null ? null
                : answerRepository.findById(answer.getParentAnswerId()).orElse(null);
    }

    /** Stores the tag set of a question: the rows of {@code question_tags} are replaced as a whole. */
    /** Replaces the question's topics with already-validated ids and shows them on the object in hand. */
    private void fileUnderTopics(Question question, List<Integer> topicIds) {
        topicLinks.replace(ak.dev.nibras.app.knowledge.topics.TopicLinks.Kind.QUESTION, question.getId(), topicIds);
        question.setTopics(topicLinks.refsFor(ak.dev.nibras.app.knowledge.topics.TopicLinks.Kind.QUESTION, List.of(question.getId()))
                .getOrDefault(question.getId(), List.of()));
    }

    private void storeTags(Question question) {
        questionRepository.deleteTags(question.getId());
        if (question.getTags() != null && !question.getTags().isEmpty()) {
            questionRepository.insertTags(question.getId(), question.getTags().toArray(String[]::new));
        }
    }

    /**
     * Re-reads the row into the object in hand. An atomic counter UPDATE leaves
     * the loaded object stale; this brings it back in line before it is
     * broadcast or cached.
     */
    private void refresh(Question question) {
        questionRepository.findById(question.getId())
                .ifPresent(fresh -> ak.dev.nibras.app.common.jdbc.Aggregates.refresh(question, fresh));
    }

    private void refresh(QuestionAnswer answer) {
        answerRepository.findById(answer.getId())
                .ifPresent(fresh -> ak.dev.nibras.app.common.jdbc.Aggregates.refresh(answer, fresh));
    }
}
