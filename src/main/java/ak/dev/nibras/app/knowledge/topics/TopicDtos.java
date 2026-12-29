package ak.dev.nibras.app.knowledge.topics;

import ak.dev.nibras.app.knowledge.entity.Topic;
import ak.dev.nibras.app.knowledge.entity.TopicStatus;
import ak.dev.nibras.app.knowledge.entity.TopicVisibility;
import ak.dev.nibras.app.qna.dto.response.QuestionResponse;
import ak.dev.nibras.app.research.dto.response.ResearchSummaryResponse;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/** Response shapes of the topics API. */
public final class TopicDtos {

    private TopicDtos() { }

    /** A topic as members see it. {@code followedByMe} is null for anonymous callers. */
    public record TopicDto(Integer id, String slug, Integer parentId,
                           String nameEn, String nameAr, String nameCkb,
                           String descriptionEn, String descriptionAr, String descriptionCkb,
                           int sortOrder, long followerCount, Boolean followedByMe) {

        public static TopicDto of(Topic t, Boolean followed) {
            return new TopicDto(t.getId(), t.getSlug(), t.getParentId(), t.getNameEn(), t.getNameAr(),
                    t.getNameCkb(), t.getDescriptionEn(), t.getDescriptionAr(), t.getDescriptionCkb(),
                    t.getSortOrder(), t.getFollowerCount(), followed);
        }
    }

    /** One branch of the topic tree. */
    public record TopicNode(TopicDto topic, List<TopicNode> children) { }

    /** A topic page: the topic, where it sits, what is below it and how much is filed under it. */
    public record TopicDetail(TopicDto topic, List<TopicDto> path, List<TopicDto> children,
                              long researchCount, long questionCount) { }

    /** A topic as admins see it: the member view plus its workflow state. */
    public record AdminTopicDto(TopicDto topic, TopicStatus status, TopicVisibility visibility,
                                LocalDateTime archivedAt, LocalDateTime createdAt, LocalDateTime updatedAt) {

        public static AdminTopicDto of(Topic t) {
            return new AdminTopicDto(TopicDto.of(t, null), t.getStatus(), t.getVisibility(), t.getArchivedAt(),
                    t.getCreatedAt(), t.getUpdatedAt());
        }
    }

    /** A proposal and its outcome. */
    public record TopicProposalDto(Integer id, String slug, Integer parentId,
                                   String nameEn, String nameAr, String nameCkb,
                                   String descriptionEn, String descriptionAr, String descriptionCkb,
                                   TopicStatus status, String reviewNote,
                                   UUID proposedBy, String proposedByUsername,
                                   LocalDateTime proposedAt, LocalDateTime reviewedAt) {

        public static TopicProposalDto of(Topic t, String proposerUsername) {
            return new TopicProposalDto(t.getId(), t.getSlug(), t.getParentId(), t.getNameEn(), t.getNameAr(),
                    t.getNameCkb(), t.getDescriptionEn(), t.getDescriptionAr(), t.getDescriptionCkb(),
                    t.getStatus(), t.getReviewNote(), t.getProposedBy(), proposerUsername,
                    t.getCreatedAt(), t.getReviewedAt());
        }
    }

    /** One entry of the followed-topics feed: a paper, a question or a post. */
    public record TopicFeedItem(String type, LocalDateTime at,
                                ResearchSummaryResponse research, QuestionResponse question,
                                ak.dev.nibras.app.post.dto.FeedItemResponse post) {

        public static TopicFeedItem research(ResearchSummaryResponse r, LocalDateTime at) {
            return new TopicFeedItem("RESEARCH", at, r, null, null);
        }

        public static TopicFeedItem question(QuestionResponse q, LocalDateTime at) {
            return new TopicFeedItem("QUESTION", at, null, q, null);
        }

        public static TopicFeedItem post(ak.dev.nibras.app.post.dto.FeedItemResponse p, LocalDateTime at) {
            return new TopicFeedItem("POST", at, null, null, p);
        }
    }
}
