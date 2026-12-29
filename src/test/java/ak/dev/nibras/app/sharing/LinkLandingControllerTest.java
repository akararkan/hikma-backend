package ak.dev.nibras.app.sharing;

import ak.dev.nibras.app.notify.NotificationFeatureGuard;
import ak.dev.nibras.app.share.FrontendUrlResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The crawler-facing side: correct Open Graph on public content, the generic card for everything else, no leaks. */
class LinkLandingControllerTest {

    ShareLinkService links = mock(ShareLinkService.class);
    ShareableContentService content = mock(ShareableContentService.class);
    FrontendUrlResolver frontend = mock(FrontendUrlResolver.class);
    NotificationFeatureGuard guard = new NotificationFeatureGuard();
    ShareProperties props = new ShareProperties();
    LinkLandingController controller;
    UUID id = UUID.randomUUID(), author = UUID.randomUUID();

    @BeforeEach void setUp() {
        ReflectionTestUtils.setField(guard, "linkPages", true);
        ReflectionTestUtils.setField(guard, "notifications", true);
        ReflectionTestUtils.setField(guard, "share", true);
        props.setWebDomain("https://nibras.example");
        when(frontend.resolve()).thenReturn("https://app.nibras.example");
        controller = new LinkLandingController(links, content, props, frontend, guard);
    }

    private ShareLinkService.Link link(ShareContentType t, boolean revoked) {
        return new ShareLinkService.Link(UUID.randomUUID(), "k3Fx9QaP2z", t, id, author, revoked);
    }

    private ShareableContent item(boolean approved, boolean publicToAnyone, String caption, String fullName) {
        return new ShareableContent(ShareContentType.POST, id, null, true, approved, ShareMatrix.Visibility.PUBLIC, author, "aryan", fullName, null,
                caption, "https://cdn.example/t.jpg", 1000, 800, 1.25, null, null, true, true, false, true, publicToAnyone, null);
    }

    @Test void aPublicPostRendersOpenGraphTwitterAndOpenInApp() {
        when(links.findByToken("k3Fx9QaP2z")).thenReturn(Optional.of(link(ShareContentType.POST, false)));
        when(links.urlOf(any())).thenReturn("https://nibras.example/p/k3Fx9QaP2z");
        when(content.resolve(ShareContentType.POST, id, null)).thenReturn(item(true, true, "Hello world", "Aryan K"));
        ResponseEntity<String> r = controller.tokenPage("k3Fx9QaP2z");
        String html = r.getBody();
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(html).contains("property=\"og:title\" content=\"Aryan K on Nibras\"")
                .contains("property=\"og:description\" content=\"Hello world\"")
                .contains("property=\"og:image\" content=\"https://nibras.example/share-preview/k3Fx9QaP2z.png\"")
                .contains("property=\"og:image:width\" content=\"1200\"").contains("property=\"og:image:height\" content=\"630\"")
                .contains("property=\"og:image:alt\"").contains("property=\"og:url\" content=\"https://nibras.example/p/k3Fx9QaP2z\"")
                .contains("property=\"og:type\" content=\"article\"").contains("name=\"twitter:card\" content=\"summary_large_image\"")
                .contains("href=\"ikamobileapp://posts/" + id + "\"").contains("Open in app")
                .contains("play.google.com").contains("apps.apple.com")
                .doesNotContain("noindex");
        assertThat(r.getHeaders().getFirst("Content-Security-Policy")).contains("default-src 'none'");
    }

    @Test void userControlledTextIsEscaped() {
        when(links.findByToken("k3Fx9QaP2z")).thenReturn(Optional.of(link(ShareContentType.POST, false)));
        when(links.urlOf(any())).thenReturn("https://nibras.example/p/k3Fx9QaP2z");
        when(content.resolve(ShareContentType.POST, id, null)).thenReturn(item(true, true, "<script>alert(1)</script>\" onload=\"x", "<b>Evil</b> & Co"));
        String html = controller.tokenPage("k3Fx9QaP2z").getBody();
        assertThat(html).doesNotContain("<script>alert").doesNotContain("<b>Evil</b>").contains("&lt;script&gt;").contains("&lt;b&gt;Evil&lt;/b&gt; &amp; Co");
        assertThat(html).doesNotContain("\" onload=\"x");
    }

    @Test void anUnknownTokenIs404AndARevokedOneIs410_bothGenericAndNoindex() {
        when(links.findByToken("nope123456")).thenReturn(Optional.empty());
        ResponseEntity<String> missing = controller.tokenPage("nope123456");
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(missing.getBody()).contains("noindex").doesNotContain("og:title").doesNotContain("og:image");
        when(links.findByToken("k3Fx9QaP2z")).thenReturn(Optional.of(link(ShareContentType.POST, true)));
        assertThat(controller.tokenPage("k3Fx9QaP2z").getStatusCode()).isEqualTo(HttpStatus.GONE);
    }

    @Test void deletedOrNotApprovedContentIs404WithNoDetails() {
        when(links.findByToken("k3Fx9QaP2z")).thenReturn(Optional.of(link(ShareContentType.POST, false)));
        when(content.resolve(ShareContentType.POST, id, null)).thenReturn(item(false, false, "secret caption", "Secret Name"));
        ResponseEntity<String> r = controller.tokenPage("k3Fx9QaP2z");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(r.getBody()).doesNotContain("secret caption").doesNotContain("Secret Name").contains("noindex");
        when(content.resolve(ShareContentType.POST, id, null)).thenReturn(ShareableContent.unavailable(ShareContentType.POST, id, ShareMatrix.Unavailable.REMOVED));
        assertThat(controller.tokenPage("k3Fx9QaP2z").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test void existingButNonPublicContentShowsTheGenericCardWithoutTitleImageOrAuthor() {
        when(links.findByToken("k3Fx9QaP2z")).thenReturn(Optional.of(link(ShareContentType.POST, false)));
        when(content.resolve(ShareContentType.POST, id, null)).thenReturn(item(true, false, "friends only caption", "Friend Author"));
        ResponseEntity<String> r = controller.tokenPage("k3Fx9QaP2z");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).contains("noindex").contains("share-preview/brand.png")
                .doesNotContain("friends only caption").doesNotContain("Friend Author").doesNotContain("aryan").doesNotContain(id.toString());
    }

    @Test void thePreviewImageIsTheBrandCardForAnythingThatIsNotPublic() throws Exception {
        when(links.findByToken("k3Fx9QaP2z")).thenReturn(Optional.of(link(ShareContentType.POST, false)));
        when(content.resolve(ShareContentType.POST, id, null)).thenReturn(item(true, false, "x", "y"));
        ResponseEntity<byte[]> r = controller.tokenPreview("k3Fx9QaP2z");
        assertThat(r.getBody()).isEqualTo(SharePreviewImage.brandCard());
        assertThat(r.getHeaders().getCacheControl()).contains("no-store");
        assertThat(ImageIO.read(new ByteArrayInputStream(r.getBody())).getWidth()).isEqualTo(1200);
        when(links.findByToken("zzzzzzzzzz")).thenReturn(Optional.empty());
        assertThat(controller.tokenPreview("zzzzzzzzzz").getBody()).isEqualTo(SharePreviewImage.brandCard());
    }

    @Test void aPublicProfileRendersAndAPrivateOneDoesNot() {
        ShareableContent pub = new ShareableContent(ShareContentType.PROFILE, author, null, true, true, ShareMatrix.Visibility.PUBLIC, author, "aryan", "Aryan K", null,
                null, null, null, null, null, null, null, true, false, false, true, true, null);
        when(content.resolve(ShareContentType.PROFILE, "aryan", null)).thenReturn(pub);
        when(links.profileUrl("aryan")).thenReturn("https://nibras.example/u/aryan");
        String html = controller.profilePage("aryan").getBody();
        assertThat(html).contains("og:type\" content=\"profile\"").contains("Aryan K (@aryan) on Nibras").contains("ikamobileapp://users/" + author);
        ShareableContent priv = new ShareableContent(ShareContentType.PROFILE, author, null, true, true, ShareMatrix.Visibility.FOLLOWERS_ONLY, author, "aryan", "Aryan K", null,
                null, null, null, null, null, null, null, true, false, false, true, false, null);
        when(content.resolve(ShareContentType.PROFILE, "aryan", null)).thenReturn(priv);
        assertThat(controller.profilePage("aryan").getBody()).doesNotContain("Aryan").contains("noindex");
    }

    @Test void theVerificationFilesAreWellFormed() {
        var al = controller.assetLinks().getBody();
        assertThat(al).hasSize(1);
        assertThat(al.get(0)).containsKey("relation");
        @SuppressWarnings("unchecked") var target = (java.util.Map<String, Object>) al.get(0).get("target");
        assertThat(target).containsEntry("namespace", "android_app").containsEntry("package_name", "com.ika.mobile");
        assertThat((java.util.List<?>) target.get("sha256_cert_fingerprints")).isNotEmpty();

        var aasa = controller.aasa();
        assertThat(aasa.getStatusCode()).isEqualTo(HttpStatus.OK);                // never a redirect
        assertThat(aasa.getHeaders().getContentType().toString()).contains("application/json");
        String json = aasa.getBody().toString();
        assertThat(json).contains("TEAMID0000.com.ika.mobile").contains("/p/*").contains("/r/*").contains("/u/*");
        assertThat(json.length()).isLessThan(128 * 1024);
    }

    @Test void theFeatureFlagTurnsEveryPageIntoTheGenericNotFound() {
        ReflectionTestUtils.setField(guard, "linkPages", false);
        assertThat(controller.tokenPage("k3Fx9QaP2z").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(controller.profilePage("aryan").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
