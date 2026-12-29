package ak.dev.nibras.app.knowledge.topics;

import ak.dev.nibras.app.common.pagination.CursorSlice;
import ak.dev.nibras.app.cqrs.Command;
import ak.dev.nibras.app.cqrs.Query;
import ak.dev.nibras.app.cqrs.flex.CurrentUser;
import ak.dev.nibras.app.cqrs.flex.FlexEndpoint;
import ak.dev.nibras.app.knowledge.entity.TopicVisibility;
import ak.dev.nibras.app.knowledge.topics.TopicDtos.*;
import ak.dev.nibras.app.qna.dto.response.QuestionResponse;
import ak.dev.nibras.app.research.dto.response.ResearchSummaryResponse;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestMethod;

import java.util.List;
import java.util.UUID;

/**
 * The topics API. Each record is the request object and, through
 * {@link FlexEndpoint}, the declaration of its route; handlers are in
 * {@link TopicHandlers}. {@code ref} accepts a topic's numeric id or its slug.
 */
public final class TopicContracts {

    private TopicContracts() { }

    // ── reading ───────────────────────────────────────────────────────────

    @FlexEndpoint(method = RequestMethod.GET, path = "/api/v1/topics/tree")
    public record TopicTreeQuery(@CurrentUser(required = false) UUID viewerId)
            implements Query<List<TopicNode>> { }

    @FlexEndpoint(method = RequestMethod.GET, path = "/api/v1/topics/{ref}")
    public record TopicDetailQuery(@CurrentUser(required = false) UUID viewerId, @NotBlank String ref)
            implements Query<TopicDetail> { }

    @FlexEndpoint(method = RequestMethod.GET, path = "/api/v1/topics/{ref}/research")
    public record TopicResearchQuery(@CurrentUser(required = false) UUID viewerId, @NotBlank String ref,
                                     String cursor, Integer limit, Boolean includeSubtopics)
            implements Query<CursorSlice<ResearchSummaryResponse>> { }

    @FlexEndpoint(method = RequestMethod.GET, path = "/api/v1/topics/{ref}/questions")
    public record TopicQuestionsQuery(@CurrentUser(required = false) UUID viewerId, @NotBlank String ref,
                                      String cursor, Integer limit, Boolean includeSubtopics)
            implements Query<CursorSlice<QuestionResponse>> { }

    /** Posts and reels filed under the topic (and, by default, its subtopics), newest first. */
    @FlexEndpoint(method = RequestMethod.GET, path = "/api/v1/topics/{ref}/posts")
    public record TopicPostsQuery(@CurrentUser(required = false) UUID viewerId, @NotBlank String ref,
                                  String cursor, Integer limit, Boolean includeSubtopics)
            implements Query<CursorSlice<ak.dev.nibras.app.post.dto.FeedItemResponse>> { }

    // ── following ─────────────────────────────────────────────────────────

    @FlexEndpoint(method = RequestMethod.GET, path = "/api/v1/topics/following")
    public record FollowedTopicsQuery(@CurrentUser UUID userId) implements Query<List<TopicDto>> { }

    @FlexEndpoint(method = RequestMethod.GET, path = "/api/v1/topics/following/feed")
    public record FollowedTopicsFeedQuery(@CurrentUser UUID userId, String cursor, Integer limit)
            implements Query<CursorSlice<TopicFeedItem>> { }

    @FlexEndpoint(method = RequestMethod.POST, path = "/api/v1/topics/{ref}/follow")
    public record FollowTopicCommand(@CurrentUser UUID userId, @NotBlank String ref) implements Command<TopicDto> { }

    @FlexEndpoint(method = RequestMethod.DELETE, path = "/api/v1/topics/{ref}/follow")
    public record UnfollowTopicCommand(@CurrentUser UUID userId, @NotBlank String ref) implements Command<TopicDto> { }

    // ── proposing ─────────────────────────────────────────────────────────

    @FlexEndpoint(method = RequestMethod.POST, path = "/api/v1/topics/proposals", status = HttpStatus.CREATED)
    public record ProposeTopicCommand(@CurrentUser UUID userId,
                                      @NotBlank @Size(max = 100) String nameEn,
                                      @NotBlank @Size(max = 100) String nameAr,
                                      @NotBlank @Size(max = 100) String nameCkb,
                                      Integer parentId,
                                      @Size(max = 500) String descriptionEn,
                                      @Size(max = 500) String descriptionAr,
                                      @Size(max = 500) String descriptionCkb)
            implements Command<TopicProposalDto> { }

    @FlexEndpoint(method = RequestMethod.GET, path = "/api/v1/topics/proposals/mine")
    public record MyTopicProposalsQuery(@CurrentUser UUID userId) implements Query<List<TopicProposalDto>> { }

    // ── admin review ──────────────────────────────────────────────────────

    @FlexEndpoint(method = RequestMethod.GET, path = "/api/v1/admin/knowledge/topics/pending")
    public record PendingTopicProposalsQuery(@CurrentUser UUID adminId) implements Query<List<TopicProposalDto>> { }

    @FlexEndpoint(method = RequestMethod.POST, path = "/api/v1/admin/knowledge/topics/{id}/approve", stepUp = true)
    public record ApproveTopicCommand(@CurrentUser UUID adminId, @NotNull Integer id, @Size(max = 500) String note)
            implements Command<AdminTopicDto> { }

    @FlexEndpoint(method = RequestMethod.POST, path = "/api/v1/admin/knowledge/topics/{id}/reject", stepUp = true)
    public record RejectTopicCommand(@CurrentUser UUID adminId, @NotNull Integer id,
                                     @NotBlank @Size(max = 500) String note)
            implements Command<AdminTopicDto> { }

    /**
     * Moves a topic in the tree and sets how it is shown. Each field is optional;
     * {@code toRoot = true} detaches it from its parent.
     */
    @FlexEndpoint(method = RequestMethod.PATCH, path = "/api/v1/admin/knowledge/topics/{id}/placement", stepUp = true)
    public record PlaceTopicCommand(@CurrentUser UUID adminId, @NotNull Integer id,
                                    Integer parentId, Boolean toRoot,
                                    @Min(0) Integer sortOrder, TopicVisibility visibility,
                                    @Size(max = 500) String descriptionEn,
                                    @Size(max = 500) String descriptionAr,
                                    @Size(max = 500) String descriptionCkb)
            implements Command<AdminTopicDto> { }
}
