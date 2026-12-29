package ak.dev.nibras.app.knowledge.topics;

import ak.dev.nibras.app.admin.support.AdminAuditor;
import ak.dev.nibras.app.audit.enums.AuditOperation;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ConflictException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.pagination.CursorSlice;
import ak.dev.nibras.app.common.pagination.Keyset;
import ak.dev.nibras.app.common.service.SocialGuard;
import ak.dev.nibras.app.cqrs.CommandHandler;
import ak.dev.nibras.app.cqrs.QueryHandler;
import ak.dev.nibras.app.knowledge.entity.Topic;
import ak.dev.nibras.app.knowledge.entity.TopicStatus;
import ak.dev.nibras.app.knowledge.entity.TopicVisibility;
import ak.dev.nibras.app.knowledge.repository.TopicRepository;
import ak.dev.nibras.app.knowledge.topics.TopicContracts.*;
import ak.dev.nibras.app.knowledge.topics.TopicDtos.*;
import ak.dev.nibras.app.post.cassandra.service.PostTopicIndex;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.qna.dto.response.QuestionResponse;
import ak.dev.nibras.app.qna.entity.Question;
import ak.dev.nibras.app.qna.repository.QuestionRepository;
import ak.dev.nibras.app.qna.service.QuestionService;
import ak.dev.nibras.app.research.dto.response.ResearchSummaryResponse;
import ak.dev.nibras.app.research.entity.Research;
import ak.dev.nibras.app.research.repository.ResearchRepository;
import ak.dev.nibras.app.research.service.ResearchService;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.CacheManager;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Command and query handlers of the topics API ({@link TopicContracts}). */
public final class TopicHandlers {

    private TopicHandlers() { }

    /** Members propose; scholars and researchers know the field well enough to. */
    private static final String MAY_PROPOSE = "isAuthenticated()";
    private static final String ADMIN = "hasRole('ADMIN')";
    /** A member can have this many proposals waiting at once. */
    static final int MAX_PENDING_PER_MEMBER = 5;

    // ══════════════════════════════════════════════════════════════════════
    //  Shared reads
    // ══════════════════════════════════════════════════════════════════════

    /** The taxonomy as one in-memory tree per request, plus the lookups every handler needs. */
    @Component
    @RequiredArgsConstructor
    public static class TopicReads {

        private final TopicRepository topics;
        private final TopicFollowStore follows;

        public TopicTree tree() {
            return new TopicTree(topics.findAll());
        }

        /** An approved, public topic by id or slug — anything else is "not found" to members. */
        public Topic usable(TopicTree tree, String ref) {
            return tree.find(ref).filter(Topic::isUsable)
                    .orElseThrow(() -> new ResourceNotFoundException("Topic", "ref", ref));
        }

        public Set<Integer> followed(UUID viewerId) {
            return viewerId == null ? Set.of() : follows.followedSet(viewerId);
        }

        public TopicDto dto(Topic t, UUID viewerId, Set<Integer> followed) {
            return TopicDto.of(t, viewerId == null ? null : followed.contains(t.getId()));
        }

        /** The topic plus its usable subtopics, when asked for (the default). */
        public Integer[] scope(TopicTree tree, Topic topic, Boolean includeSubtopics) {
            Set<Integer> ids = Boolean.FALSE.equals(includeSubtopics)
                    ? Set.of(topic.getId())
                    : tree.withDescendants(topic.getId(), Topic::isUsable);
            return ids.toArray(Integer[]::new);
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    //  Reading
    // ══════════════════════════════════════════════════════════════════════

    @Component
    @RequiredArgsConstructor
    public static class TreeHandler implements QueryHandler<TopicTreeQuery, List<TopicNode>> {

        private final TopicReads reads;

        @Override
        public List<TopicNode> handle(TopicTreeQuery q) {
            TopicTree tree = reads.tree();
            Set<Integer> followed = reads.followed(q.viewerId());
            return branch(tree, null, q.viewerId(), followed);
        }

        private List<TopicNode> branch(TopicTree tree, Integer parentId, UUID viewer, Set<Integer> followed) {
            return tree.childrenOf(parentId, Topic::isUsable).stream()
                    .map(t -> new TopicNode(reads.dto(t, viewer, followed), branch(tree, t.getId(), viewer, followed)))
                    .toList();
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class DetailHandler implements QueryHandler<TopicDetailQuery, TopicDetail> {

        private final TopicReads reads;
        private final TopicLinks links;

        @Override
        public TopicDetail handle(TopicDetailQuery q) {
            TopicTree tree = reads.tree();
            Topic topic = reads.usable(tree, q.ref());
            Set<Integer> followed = reads.followed(q.viewerId());
            Set<Integer> scope = tree.withDescendants(topic.getId(), Topic::isUsable);
            return new TopicDetail(
                    reads.dto(topic, q.viewerId(), followed),
                    tree.path(topic).stream().map(t -> reads.dto(t, q.viewerId(), followed)).toList(),
                    tree.childrenOf(topic.getId(), Topic::isUsable).stream()
                            .map(t -> reads.dto(t, q.viewerId(), followed)).toList(),
                    links.countPublishedResearch(scope),
                    links.countLiveQuestions(scope));
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class ResearchInTopicHandler
            implements QueryHandler<TopicResearchQuery, CursorSlice<ResearchSummaryResponse>> {

        private final TopicReads reads;
        private final ResearchRepository research;
        private final ResearchService researchService;
        private final SocialGuard socialGuard;

        @Override
        public CursorSlice<ResearchSummaryResponse> handle(TopicResearchQuery q) {
            TopicTree tree = reads.tree();
            Integer[] scope = reads.scope(tree, reads.usable(tree, q.ref()), q.includeSubtopics());
            Keyset after = Keyset.decode(q.cursor());
            int size = Keyset.clamp(q.limit());
            List<Research> rows = research.findPublishedInTopicsKeyset(scope, blocked(socialGuard, q.viewerId()),
                    after == null ? null : after.time(), after == null ? null : after.id(), size + 1);
            return CursorSlice.of(rows, size, r -> new Keyset(r.getPublishedAt(), r.getId()),
                    page -> researchService.summarize(page, q.viewerId()));
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class QuestionsInTopicHandler
            implements QueryHandler<TopicQuestionsQuery, CursorSlice<QuestionResponse>> {

        private final TopicReads reads;
        private final QuestionRepository questions;
        private final QuestionService questionService;
        private final SocialGuard socialGuard;

        @Override
        public CursorSlice<QuestionResponse> handle(TopicQuestionsQuery q) {
            TopicTree tree = reads.tree();
            Integer[] scope = reads.scope(tree, reads.usable(tree, q.ref()), q.includeSubtopics());
            Keyset after = Keyset.decode(q.cursor());
            int size = Keyset.clamp(q.limit());
            List<Question> rows = questions.findInTopicsKeyset(scope, q.viewerId(), blocked(socialGuard, q.viewerId()),
                    after == null ? null : after.time(), after == null ? null : after.id(), size + 1);
            return CursorSlice.of(rows, size, r -> new Keyset(r.getCreatedAt(), r.getId()),
                    page -> questionService.toResponses(page, q.viewerId()));
        }
    }

    /**
     * Posts of a topic. Only public posts (or the viewer's own) whose author is
     * not in a block relation with the viewer; held, removed and deleted posts
     * are dropped by the hydrator like on every other list.
     */
    @Component
    @RequiredArgsConstructor
    public static class PostsInTopicHandler
            implements QueryHandler<TopicPostsQuery, CursorSlice<ak.dev.nibras.app.post.dto.FeedItemResponse>> {

        private final TopicReads reads;
        private final PublicPosts publicPosts;

        @Override
        public CursorSlice<ak.dev.nibras.app.post.dto.FeedItemResponse> handle(TopicPostsQuery q) {
            TopicTree tree = reads.tree();
            Integer[] scope = reads.scope(tree, reads.usable(tree, q.ref()), q.includeSubtopics());
            int size = Keyset.clamp(q.limit());
            List<PostTopicIndex.Entry> rows = publicPosts.page(List.of(scope), Keyset.decode(q.cursor()), size + 1);
            return CursorSlice.of(rows, size, PostTopicIndex.Entry::keyset,
                    page -> publicPosts.cards(page.stream().map(PostTopicIndex.Entry::postId).toList(), q.viewerId()));
        }
    }

    /** Index rows of topic posts the viewer may see, and their feed cards. */
    @Component
    @RequiredArgsConstructor
    public static class PublicPosts {

        private final PostTopicIndex index;
        private final PostByIdRepository posts;
        private final PostHydrator hydrator;
        private final SocialGuard socialGuard;

        List<PostTopicIndex.Entry> page(Collection<Integer> topicIds, Keyset after, int limit) {
            return index.page(topicIds, after, limit);
        }

        List<ak.dev.nibras.app.post.dto.FeedItemResponse> cards(List<UUID> ids, UUID viewerId) {
            if (ids.isEmpty()) return List.of();
            Set<UUID> blocked = viewerId == null ? Set.of() : new HashSet<>(socialGuard.findRelatedBlockedIds(viewerId));
            Set<UUID> visible = new HashSet<>();
            posts.findAllById(ids).forEach(p -> {
                boolean mine = viewerId != null && viewerId.equals(p.getAuthorId());
                boolean open = p.getVisibility() == null || "PUBLIC".equalsIgnoreCase(p.getVisibility());
                if ((mine || open) && !blocked.contains(p.getAuthorId())) visible.add(p.getId());
            });
            return hydrator.hydrateByIds(ids.stream().filter(visible::contains).toList());
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    //  Following
    // ══════════════════════════════════════════════════════════════════════

    @Component
    @RequiredArgsConstructor
    public static class FollowedHandler implements QueryHandler<FollowedTopicsQuery, List<TopicDto>> {

        private final TopicReads reads;
        private final TopicFollowStore follows;

        @Override
        public List<TopicDto> handle(FollowedTopicsQuery q) {
            TopicTree tree = reads.tree();
            return follows.followedBy(q.userId()).stream()
                    .map(tree::get).flatMap(Optional::stream)
                    .filter(Topic::isUsable)
                    .map(t -> TopicDto.of(t, true))
                    .toList();
        }
    }

    /**
     * Papers and questions filed under the topics the member follows (and their
     * subtopics), newest first, one cursor for both kinds.
     */
    @Component
    @RequiredArgsConstructor
    public static class FollowedFeedHandler implements QueryHandler<FollowedTopicsFeedQuery, CursorSlice<TopicFeedItem>> {

        private final TopicReads reads;
        private final TopicFollowStore follows;
        private final ResearchRepository research;
        private final QuestionRepository questions;
        private final ResearchService researchService;
        private final QuestionService questionService;
        private final SocialGuard socialGuard;

        private final PublicPosts publicPosts;

        private record Entry(LocalDateTime at, UUID id, Research research, Question question, boolean post) { }

        @Override
        public CursorSlice<TopicFeedItem> handle(FollowedTopicsFeedQuery q) {
            TopicTree tree = reads.tree();
            Set<Integer> scope = new LinkedHashSet<>();
            for (Integer id : follows.followedBy(q.userId())) {
                scope.addAll(tree.withDescendants(id, Topic::isUsable));
            }
            if (scope.isEmpty()) return CursorSlice.empty();

            Keyset after = Keyset.decode(q.cursor());
            int size = Keyset.clamp(q.limit());
            Integer[] topicIds = scope.toArray(Integer[]::new);
            UUID[] blocked = blocked(socialGuard, q.userId());
            LocalDateTime t = after == null ? null : after.time();
            UUID id = after == null ? null : after.id();

            // Each source returns its own next size+1 rows; the merged page takes
            // the newest size+1 of those, so the cursor stays exact for both.
            List<Entry> merged = new ArrayList<>();
            research.findPublishedInTopicsKeyset(topicIds, blocked, t, id, size + 1)
                    .forEach(r -> merged.add(new Entry(r.getPublishedAt(), r.getId(), r, null, false)));
            questions.findInTopicsKeyset(topicIds, q.userId(), blocked, t, id, size + 1)
                    .forEach(x -> merged.add(new Entry(x.getCreatedAt(), x.getId(), null, x, false)));
            publicPosts.page(scope, after, size + 1)
                    .forEach(p -> merged.add(new Entry(p.keyset().time(), p.postId(), null, null, true)));
            // Same order as SQL's (time DESC, id DESC): PostgreSQL compares uuids
            // byte by byte, which is the order of their hex text, not UUID.compareTo.
            merged.sort(Comparator.comparing(Entry::at)
                    .thenComparing(e -> e.id().toString()).reversed());
            List<Entry> window = merged.subList(0, Math.min(merged.size(), size + 1));

            return CursorSlice.of(new ArrayList<>(window), size, e -> new Keyset(e.at(), e.id()), page -> {
                List<Research> papers = page.stream().map(Entry::research).filter(Objects::nonNull).toList();
                List<Question> asked = page.stream().map(Entry::question).filter(Objects::nonNull).toList();
                Map<UUID, ResearchSummaryResponse> paperCards = byId(researchService.summarize(papers, q.userId()),
                        ResearchSummaryResponse::id);
                Map<UUID, QuestionResponse> questionCards = byId(questionService.toResponses(asked, q.userId()),
                        QuestionResponse::id);
                Map<UUID, ak.dev.nibras.app.post.dto.FeedItemResponse> postCards = byId(publicPosts.cards(
                        page.stream().filter(Entry::post).map(Entry::id).toList(), q.userId()),
                        ak.dev.nibras.app.post.dto.FeedItemResponse::id);
                List<TopicFeedItem> items = new ArrayList<>();
                for (Entry e : page) {
                    if (e.research() != null) items.add(TopicFeedItem.research(paperCards.get(e.id()), e.at()));
                    else if (e.question() != null) items.add(TopicFeedItem.question(questionCards.get(e.id()), e.at()));
                    else if (postCards.containsKey(e.id())) items.add(TopicFeedItem.post(postCards.get(e.id()), e.at()));
                    // a post the viewer may not see is skipped; the cursor still moves past it
                }
                return items;
            });
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class FollowHandler implements CommandHandler<FollowTopicCommand, TopicDto> {

        private final TopicReads reads;
        private final TopicFollowStore follows;

        @Override
        public TopicDto handle(FollowTopicCommand c) {
            Topic topic = reads.usable(reads.tree(), c.ref());
            follows.follow(c.userId(), topic.getId());
            topic.setFollowerCount(follows.followerCount(topic.getId()));
            return TopicDto.of(topic, true);
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class UnfollowHandler implements CommandHandler<UnfollowTopicCommand, TopicDto> {

        private final TopicReads reads;
        private final TopicFollowStore follows;

        @Override
        public TopicDto handle(UnfollowTopicCommand c) {
            // A hidden or retired topic can still be unfollowed.
            Topic topic = reads.tree().find(c.ref())
                    .filter(t -> t.getStatus() == TopicStatus.APPROVED)
                    .orElseThrow(() -> new ResourceNotFoundException("Topic", "ref", c.ref()));
            follows.unfollow(c.userId(), topic.getId());
            topic.setFollowerCount(follows.followerCount(topic.getId()));
            return TopicDto.of(topic, false);
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    //  Proposals and review
    // ══════════════════════════════════════════════════════════════════════

    @Component
    @RequiredArgsConstructor
    public static class ProposeHandler implements CommandHandler<ProposeTopicCommand, TopicProposalDto> {

        private final TopicReads reads;
        private final TopicRepository topics;
        private final UserRepository users;

        @Override
        @PreAuthorize(MAY_PROPOSE)
        public TopicProposalDto handle(ProposeTopicCommand c) {
            TopicTree tree = reads.tree();
            String nameEn = c.nameEn().trim();
            requireNewName(tree, nameEn, null);

            long pending = tree.all().stream()
                    .filter(t -> t.getStatus() == TopicStatus.PENDING && c.userId().equals(t.getProposedBy()))
                    .count();
            if (pending >= MAX_PENDING_PER_MEMBER) {
                throw new BadRequestException("You already have " + MAX_PENDING_PER_MEMBER
                        + " proposals waiting for review.", "TOO_MANY_PENDING_PROPOSALS");
            }
            if (c.parentId() != null) {
                tree.get(c.parentId()).filter(Topic::isUsable)
                        .orElseThrow(() -> new BadRequestException("The parent topic does not exist.", "INVALID_PARENT"));
                String problem = tree.placementProblem(null, c.parentId());
                if (problem != null) throw new BadRequestException(problem, "INVALID_PARENT");
            }

            Topic saved = topics.insert(Topic.builder()
                    .slug(uniqueSlug(tree, nameEn))
                    .parentId(c.parentId())
                    .nameEn(nameEn).nameAr(c.nameAr().trim()).nameCkb(c.nameCkb().trim())
                    .descriptionEn(blankToNull(c.descriptionEn()))
                    .descriptionAr(blankToNull(c.descriptionAr()))
                    .descriptionCkb(blankToNull(c.descriptionCkb()))
                    .status(TopicStatus.PENDING)
                    .visibility(TopicVisibility.PUBLIC)
                    .proposedBy(c.userId())
                    .build());
            return TopicProposalDto.of(saved, users.findById(c.userId()).map(u -> u.getUsername()).orElse(null));
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class MyProposalsHandler implements QueryHandler<MyTopicProposalsQuery, List<TopicProposalDto>> {

        private final TopicRepository topics;

        @Override
        public List<TopicProposalDto> handle(MyTopicProposalsQuery q) {
            return topics.findAll().stream()
                    .filter(t -> q.userId().equals(t.getProposedBy()))
                    .sorted(Comparator.comparing(Topic::getCreatedAt).reversed())
                    .map(t -> TopicProposalDto.of(t, null))
                    .toList();
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class PendingHandler implements QueryHandler<PendingTopicProposalsQuery, List<TopicProposalDto>> {

        private final TopicRepository topics;
        private final UserRepository users;

        @Override
        @PreAuthorize(ADMIN)
        public List<TopicProposalDto> handle(PendingTopicProposalsQuery q) {
            List<Topic> pending = topics.findAll().stream()
                    .filter(t -> t.getStatus() == TopicStatus.PENDING)
                    .sorted(Comparator.comparing(Topic::getCreatedAt))
                    .toList();
            Map<UUID, String> names = new HashMap<>();
            users.findAllById(pending.stream().map(Topic::getProposedBy).filter(Objects::nonNull).distinct().toList())
                    .forEach(u -> names.put(u.getId(), u.getUsername()));
            return pending.stream().map(t -> TopicProposalDto.of(t, names.get(t.getProposedBy()))).toList();
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class ApproveHandler implements CommandHandler<ApproveTopicCommand, AdminTopicDto> {

        private final TopicReads reads;
        private final TopicRepository topics;
        private final Review review;

        @Override
        @PreAuthorize(ADMIN)
        public AdminTopicDto handle(ApproveTopicCommand c) {
            TopicTree tree = reads.tree();
            Topic topic = review.pending(tree, c.id());
            requireNewName(tree, topic.getNameEn(), topic.getId());
            if (topic.getParentId() != null) {
                if (tree.get(topic.getParentId()).map(p -> p.getStatus() != TopicStatus.APPROVED).orElse(true)) {
                    throw new BadRequestException("The proposed parent topic is no longer available; "
                            + "move the proposal first (PATCH …/placement).", "INVALID_PARENT");
                }
                String problem = tree.placementProblem(topic.getId(), topic.getParentId());
                if (problem != null) throw new BadRequestException(problem, "INVALID_PARENT");
            }
            topic.setStatus(TopicStatus.APPROVED);
            review.decide(topic, c.adminId(), c.note());
            Topic saved = topics.update(topic);
            review.after(saved, "ADMIN_TOPIC_APPROVE", "Your topic proposal was approved",
                    "\"" + saved.getNameEn() + "\" is now a topic on Nibras. Thank you for proposing it.");
            return AdminTopicDto.of(saved);
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class RejectHandler implements CommandHandler<RejectTopicCommand, AdminTopicDto> {

        private final TopicReads reads;
        private final TopicRepository topics;
        private final Review review;

        @Override
        @PreAuthorize(ADMIN)
        public AdminTopicDto handle(RejectTopicCommand c) {
            Topic topic = review.pending(reads.tree(), c.id());
            topic.setStatus(TopicStatus.REJECTED);
            review.decide(topic, c.adminId(), c.note());
            Topic saved = topics.update(topic);
            review.after(saved, "ADMIN_TOPIC_REJECT", "Your topic proposal was not accepted",
                    "\"" + saved.getNameEn() + "\" was not added. Reason: " + c.note().trim());
            return AdminTopicDto.of(saved);
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class PlaceHandler implements CommandHandler<PlaceTopicCommand, AdminTopicDto> {

        private final TopicReads reads;
        private final TopicRepository topics;
        private final Review review;

        @Override
        @PreAuthorize(ADMIN)
        public AdminTopicDto handle(PlaceTopicCommand c) {
            TopicTree tree = reads.tree();
            Topic topic = tree.get(c.id()).filter(t -> t.getStatus() != TopicStatus.REJECTED)
                    .orElseThrow(() -> new ResourceNotFoundException("Topic", "id", c.id()));

            if (Boolean.TRUE.equals(c.toRoot())) {
                String problem = tree.placementProblem(topic.getId(), null);
                if (problem != null) throw new BadRequestException(problem, "INVALID_PARENT");
                topic.setParentId(null);
            } else if (c.parentId() != null && !c.parentId().equals(topic.getParentId())) {
                if (tree.get(c.parentId()).map(p -> p.getStatus() != TopicStatus.APPROVED).orElse(true)) {
                    throw new BadRequestException("The parent topic does not exist or is not approved.", "INVALID_PARENT");
                }
                String problem = tree.placementProblem(topic.getId(), c.parentId());
                if (problem != null) throw new BadRequestException(problem, "INVALID_PARENT");
                topic.setParentId(c.parentId());
            }
            if (c.sortOrder() != null) topic.setSortOrder(c.sortOrder());
            if (c.visibility() != null) topic.setVisibility(c.visibility());
            if (c.descriptionEn() != null) topic.setDescriptionEn(blankToNull(c.descriptionEn()));
            if (c.descriptionAr() != null) topic.setDescriptionAr(blankToNull(c.descriptionAr()));
            if (c.descriptionCkb() != null) topic.setDescriptionCkb(blankToNull(c.descriptionCkb()));

            Topic saved = topics.update(topic);
            review.after(saved, "ADMIN_TOPIC_PLACE", null, null);
            return AdminTopicDto.of(saved);
        }
    }

    /** What every admin decision on a topic does besides changing the row. */
    @Slf4j
    @Component
    @RequiredArgsConstructor
    public static class Review {

        private final AdminAuditor auditor;
        private final CacheManager cacheManager;
        private final NotificationService notifications;

        Topic pending(TopicTree tree, Integer id) {
            Topic topic = tree.get(id).orElseThrow(() -> new ResourceNotFoundException("Topic", "id", id));
            if (topic.getStatus() != TopicStatus.PENDING) {
                throw new ConflictException("This topic is not waiting for review (it is " + topic.getStatus() + ").",
                        "TOPIC_NOT_PENDING");
            }
            return topic;
        }

        void decide(Topic topic, UUID adminId, String note) {
            topic.setReviewedBy(adminId);
            topic.setReviewedAt(LocalDateTime.now());
            topic.setReviewNote(blankToNull(note));
        }

        /** Audit, refresh the cached public list, and tell the proposer (if any) what was decided. */
        void after(Topic topic, String action, String title, String body) {
            auditor.record(AuditOperation.UPDATE, "Topic", null, action,
                    "topic '" + topic.getNameEn() + "' (id=" + topic.getId() + ", status=" + topic.getStatus()
                            + ", parent=" + topic.getParentId() + ", visibility=" + topic.getVisibility() + ")");
            var cache = cacheManager.getCache("knowledge-topics");
            if (cache != null) cache.clear();
            if (title != null && topic.getProposedBy() != null) {
                try {
                    notifications.sendSystemNotification(topic.getProposedBy(), title, body);
                } catch (Exception e) {
                    log.debug("[TOPICS] notification to {} skipped: {}", topic.getProposedBy(), e.getMessage());
                }
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════

    static void requireNewName(TopicTree tree, String nameEn, Integer exceptId) {
        boolean taken = tree.all().stream()
                .filter(t -> t.getStatus() != TopicStatus.REJECTED && !t.getId().equals(exceptId))
                .anyMatch(t -> t.getNameEn() != null && t.getNameEn().trim().equalsIgnoreCase(nameEn.trim()));
        if (taken) {
            throw new ConflictException("A topic with this name already exists or is waiting for review.",
                    "TOPIC_NAME_TAKEN");
        }
    }

    public static String uniqueSlug(TopicTree tree, String nameEn) {
        Set<String> used = tree.all().stream().map(Topic::getSlug).filter(Objects::nonNull).collect(Collectors.toSet());
        String base = Topic.slugOf(nameEn);
        String slug = base;
        for (int n = 2; used.contains(slug); n++) slug = base + "-" + n;
        return slug;
    }

    static UUID[] blocked(SocialGuard socialGuard, UUID viewerId) {
        return Sql.uuids(viewerId == null ? List.of() : socialGuard.findRelatedBlockedIds(viewerId));
    }

    static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    static <T> Map<UUID, T> byId(List<T> items, Function<T, UUID> id) {
        Map<UUID, T> out = new HashMap<>();
        for (T item : items) out.put(id.apply(item), item);
        return out;
    }
}
