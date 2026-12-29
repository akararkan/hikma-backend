package ak.dev.nibras.app.sharing;

import ak.dev.nibras.app.sharing.ShareMatrix.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/** The permission matrix of brief §10.1, one row per content type × visibility × who is asking. */
class ShareMatrixTest {

    private static Options of(ShareContentType t, Visibility v, boolean owner, boolean approved, boolean sharing, boolean story, boolean qr) {
        return ShareMatrix.options(new Input(t, v, owner, approved, sharing, story, qr));
    }

    //  type, visibility, owner, approved, sharingAllowed | send, story, link, system, qr, save   (qr switch ON)
    @ParameterizedTest(name = "{0} {1} owner={2} approved={3} sharing={4} -> send={5} story={6} link={7} system={8} qr={9}")
    @CsvSource({
            "POST,   PUBLIC,         false, true,  true,  true,  true,  true,  true,  true",
            "REEL,   PUBLIC,         false, true,  true,  true,  true,  true,  true,  true",
            "POST,   FOLLOWERS_ONLY, false, true,  true,  true,  false, false, false, false",
            "REEL,   FOLLOWERS_ONLY, true,  true,  true,  true,  false, false, false, false",
            "POST,   ONLY_ME,        true,  true,  true,  false, false, false, false, false",
            "POST,   PUBLIC,         false, true,  false, false, false, false, false, false",   // owner turned sharing off
            "POST,   PUBLIC,         true,  true,  false, true,  true,  true,  true,  true",    // ... but the owner may still share
            "POST,   PUBLIC,         false, false, true,  false, false, false, false, false",   // pending / rejected
            "STORY,  ONLY_ME,        true,  true,  true,  true,  false, false, false, false",   // own story: chats only
            "STORY,  ONLY_ME,        false, true,  true,  false, false, false, false, false",   // someone else's story
            "PROFILE,PUBLIC,         false, true,  true,  true,  false, true,  true,  true",
            "TAG,    PUBLIC,         false, true,  true,  true,  false, true,  true,  false",   // tag pages have no QR
    })
    void matrix(ShareContentType type, Visibility vis, boolean owner, boolean approved, boolean sharing,
                boolean send, boolean story, boolean link, boolean system, boolean qr) {
        Options o = of(type, vis, owner, approved, sharing, true, true);
        assertThat(o.allowed().sendInApp()).as("send").isEqualTo(send);
        assertThat(o.allowed().addToStory()).as("story").isEqualTo(story);
        assertThat(o.allowed().copyLink()).as("link").isEqualTo(link);
        assertThat(o.allowed().systemShare()).as("system").isEqualTo(system);
        assertThat(o.allowed().qr()).as("qr").isEqualTo(qr);
        assertThat(o.allowed().save()).as("save is never offered in v1").isFalse();
        assertThat(o.shareable()).isEqualTo(send);
    }

    @Test void whyNotIsExplained() {
        assertThat(of(ShareContentType.POST, Visibility.PUBLIC, false, false, true, true, true).unavailable()).isEqualTo(Unavailable.NOT_APPROVED);
        assertThat(of(ShareContentType.POST, Visibility.ONLY_ME, true, true, true, true, true).unavailable()).isEqualTo(Unavailable.NOT_VISIBLE);
        assertThat(of(ShareContentType.POST, Visibility.PUBLIC, false, true, false, true, true).unavailable()).isEqualTo(Unavailable.SHARING_DISABLED);
        assertThat(of(ShareContentType.STORY, Visibility.ONLY_ME, false, true, true, true, true).unavailable()).isEqualTo(Unavailable.NOT_VISIBLE);
        Options friends = of(ShareContentType.POST, Visibility.FOLLOWERS_ONLY, false, true, true, true, true);
        assertThat(friends.reasons()).containsEntry("copyLink", "FRIENDS_ONLY").containsEntry("addToStory", "FRIENDS_ONLY")
                .containsEntry("systemShare", "FRIENDS_ONLY").containsEntry("qr", "FRIENDS_ONLY");
    }

    @Test void storyReshareSwitchesAndQrFlag() {
        Options noStory = of(ShareContentType.POST, Visibility.PUBLIC, false, true, true, false, true);
        assertThat(noStory.allowed().addToStory()).isFalse();
        assertThat(noStory.reasons()).containsEntry("addToStory", "OWNER_DISABLED");
        Options qrOff = of(ShareContentType.REEL, Visibility.PUBLIC, false, true, true, true, false);
        assertThat(qrOff.allowed().qr()).isFalse();
        assertThat(qrOff.reasons()).containsEntry("qr", "NOT_SUPPORTED");        // QR is phase 3 (owner decision 13)
    }
}
