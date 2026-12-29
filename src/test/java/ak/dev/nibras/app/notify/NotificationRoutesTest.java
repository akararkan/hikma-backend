package ak.dev.nibras.app.notify;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationRoutesTest {

    private static final UUID ID = UUID.fromString("6f1c0a5e-0000-4000-8000-000000000001");

    @Test void routesFollowTheProjectGrammar() {
        assertThat(NotificationRoutes.of("POST_COMMENTED", "Post", ID)).isEqualTo("/posts/" + ID);
        assertThat(NotificationRoutes.of("POST_REACTED", "Reel", ID)).isEqualTo("/reels/" + ID);
        assertThat(NotificationRoutes.of("STORY_REACTED", "Story", ID)).isEqualTo("/stories/" + ID);
        assertThat(NotificationRoutes.of("NEW_MESSAGE", "Conversation", ID)).isEqualTo("/chat/" + ID);
        assertThat(NotificationRoutes.of("NEW_FOLLOWER", "User", ID)).isEqualTo("/users/" + ID);
        assertThat(NotificationRoutes.of("CONTENT_REVIEW", "UploadJob", ID)).isEqualTo("/create/uploads/" + ID);
    }

    @Test void fixedRoutesIgnoreTheResource() {
        assertThat(NotificationRoutes.of("MESSAGE_REQUEST", "Conversation", ID)).isEqualTo("/chat/requests");
        assertThat(NotificationRoutes.of("FOLLOW_REQUEST", "User", ID)).isEqualTo("/follow-requests");
        assertThat(NotificationRoutes.of("SECURITY_LOGIN", null, null)).isEqualTo("/settings/security");
        assertThat(NotificationRoutes.of("ACCOUNT_WARNING", null, null)).isEqualTo("/settings/security");
    }

    @Test void nothingToOpenMeansNoRouteNeverACrash() {
        assertThat(NotificationRoutes.of("SYSTEM_MESSAGE", null, null)).isNull();
        assertThat(NotificationRoutes.of("POST_REACTED", "Post", null)).isNull();
        assertThat(NotificationRoutes.of("POST_REACTED", "Mystery", ID)).isNull();
    }

    @Test void nounsAndTargetTypes() {
        assertThat(NotificationRoutes.nounOf("Post")).isEqualTo("post");
        assertThat(NotificationRoutes.nounOf("Answer")).isEqualTo("answer");
        assertThat(NotificationRoutes.nounOf(null)).isEqualTo("other");
        assertThat(NotificationRoutes.targetTypeOf("UploadJob")).isEqualTo("UPLOAD_JOB");
        assertThat(NotificationRoutes.targetTypeOf(null)).isNull();
    }
}
