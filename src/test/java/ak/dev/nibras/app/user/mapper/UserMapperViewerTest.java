package ak.dev.nibras.app.user.mapper;

import ak.dev.nibras.app.security.ProfileViewer;
import ak.dev.nibras.app.user.dto.response.UserResponse;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.entity.UserContact;
import ak.dev.nibras.app.user.entity.UserLink;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.enums.ContactPlatform;
import ak.dev.nibras.app.user.enums.LinkPlatform;
import ak.dev.nibras.app.user.enums.Role;
import ak.dev.nibras.app.user.privacy.PrivateAccounts;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What each viewer (nobody, another member, the member, an ADMIN) gets of a member. E-mail, role and e-mail verification
 * leave the server only for the account holder and ADMIN; a PRIVATE account shows non-followers just the locked header.
 */
class UserMapperViewerTest {

    static final String SECRET_EMAIL = "owner.private@example.test";

    final UUID ownerId = UUID.randomUUID();
    final UUID otherId = UUID.randomUUID();
    final UUID followerId = UUID.randomUUID();
    final UserMapper mapper = new UserMapper();

    User owner() {
        User u = User.builder().id(ownerId).username("owner").email(SECRET_EMAIL).password("x").fname("O").lname("W")
                .role(Role.USER).emailVerifiedAt(LocalDateTime.now()).build();
        UserProfile p = UserProfile.builder().displayName("Owner W").profileBio("bio").followerCount(7).location("Erbil")
                .websiteUrl("https://owner.example.test").build();
        p.getLinks().add(UserLink.builder().platform(LinkPlatform.values()[0]).url("https://l.example.test").build());
        p.getContacts().add(UserContact.builder().platform(ContactPlatform.TELEGRAM).value("@owner").isPublic(true).build());
        u.setProfile(p);
        return u;
    }

    static ObjectMapper json() {
        return new ObjectMapper().registerModule(new JavaTimeModule()).setSerializationInclusion(JsonInclude.Include.NON_NULL);
    }

    /** Only the owner's followers see into the private account (a stand-in for the real follow lookup). */
    PrivateAccounts privateOwner() {
        return new PrivateAccounts() {
            public boolean isPrivate(UUID id) { return ownerId.equals(id); }
            public Set<UUID> privateAmong(Collection<UUID> ids) { return ids.contains(ownerId) ? Set.of(ownerId) : Set.of(); }
            public Set<UUID> hiddenFor(UUID viewer, Collection<UUID> owners) {
                return owners.contains(ownerId) && !ownerId.equals(viewer) && !followerId.equals(viewer) ? Set.of(ownerId) : Set.of();
            }
        };
    }

    @Test void anonymousGetsNoEmailRoleOrVerification_andTheJsonHasNoSuchKeys() throws Exception {
        UserResponse r = mapper.toResponse(owner(), ProfileViewer.ANONYMOUS);
        assertThat(r.email()).isNull();
        assertThat(r.role()).isNull();
        assertThat(r.isEmailVerified()).isNull();
        assertThat(r.username()).isEqualTo("owner");
        String body = json().writeValueAsString(r);
        assertThat(body).doesNotContain(SECRET_EMAIL).doesNotContain("\"email\"").doesNotContain("\"role\"").doesNotContain("isEmailVerified");
    }

    @Test void anotherMemberGetsTheSameStrangerView() {
        UserResponse r = mapper.toResponse(owner(), new ProfileViewer(otherId, false));
        assertThat(r.email()).isNull();
        assertThat(r.role()).isNull();
        assertThat(r.isEmailVerified()).isNull();
        assertThat(r.profile().displayName()).isEqualTo("Owner W");
        assertThat(r.profile().followerCount()).isEqualTo(7);
    }

    @Test void theMemberSeesTheirOwnAccountFields() {
        UserResponse r = mapper.toResponse(owner(), new ProfileViewer(ownerId, false));
        assertThat(r.email()).isEqualTo(SECRET_EMAIL);
        assertThat(r.role()).isEqualTo(Role.USER);
        assertThat(r.isEmailVerified()).isTrue();
    }

    @Test void anAdminSeesTheAccountFieldsOfAnyone() {
        UserResponse r = mapper.toResponse(owner(), new ProfileViewer(otherId, true));
        assertThat(r.email()).isEqualTo(SECRET_EMAIL);
        assertThat(r.role()).isEqualTo(Role.USER);
        assertThat(r.isEmailVerified()).isTrue();
    }

    @Test void theDefaultOverloadWithoutASignedInUserIsTheStrangerView() {
        // no SecurityContext in a unit test (nor in a background thread): never the private view
        UserResponse r = mapper.toResponse(owner());
        assertThat(r.email()).isNull();
        assertThat(r.role()).isNull();
        assertThat(mapper.toResponse(owner(), false).email()).isNull();
        assertThat(mapper.toResponse(owner(), true).email()).isEqualTo(SECRET_EMAIL);       // the explicit "own profile" call
    }

    @Test void listsAreMappedPerViewerToo() {
        User a = owner();
        var strangers = mapper.toResponses(List.of(a), new ProfileViewer(otherId, false));
        assertThat(strangers.get(ownerId).email()).isNull();
        var admin = mapper.toResponses(List.of(a), new ProfileViewer(otherId, true));
        assertThat(admin.get(ownerId).email()).isEqualTo(SECRET_EMAIL);
        assertThat(mapper.toResponses(List.of(a)).get(ownerId).email()).isNull();
    }

    @Test void aPrivateAccountShowsAnonymousAndNonFollowersOnlyTheLockedHeader() {
        mapper.setPrivateAccounts(privateOwner());
        for (ProfileViewer v : List.of(ProfileViewer.ANONYMOUS, new ProfileViewer(otherId, false))) {
            UserResponse r = mapper.toResponse(owner(), v);
            assertThat(r.email()).isNull();
            assertThat(r.profile().displayName()).isEqualTo("Owner W");           // header stays
            assertThat(r.profile().profileBio()).isEqualTo("bio");
            assertThat(r.profile().followerCount()).isEqualTo(7);
            assertThat(r.profile().accountPrivate()).isTrue();
            assertThat(r.profile().links()).isEmpty();                             // everything else is gone
            assertThat(r.profile().contacts()).isEmpty();
            assertThat(r.profile().attachments()).isEmpty();
            assertThat(r.profile().websiteUrl()).isNull();
            assertThat(r.profile().location()).isNull();
        }
        assertThat(mapper.toResponses(List.of(owner()), ProfileViewer.ANONYMOUS).get(ownerId).profile().links()).isEmpty();
    }

    @Test void followerSelfAndAdminOfAPrivateAccountKeepTheFullProfile() {
        mapper.setPrivateAccounts(privateOwner());
        UserResponse follower = mapper.toResponse(owner(), new ProfileViewer(followerId, false));
        assertThat(follower.email()).isNull();                                     // a follower is still not the account holder
        assertThat(follower.profile().links()).hasSize(1);
        assertThat(follower.profile().location()).isEqualTo("Erbil");
        assertThat(mapper.toResponse(owner(), new ProfileViewer(ownerId, false)).profile().links()).hasSize(1);
        assertThat(mapper.toResponse(owner(), new ProfileViewer(otherId, true)).profile().links()).hasSize(1);
    }

    @Test void aFailingPrivacyLookupFailsClosedToTheHeader() {
        mapper.setPrivateAccounts(new PrivateAccounts() {
            public boolean isPrivate(UUID id) { return false; }
            public Set<UUID> privateAmong(Collection<UUID> ids) { return Set.of(); }
            public Set<UUID> hiddenFor(UUID viewer, Collection<UUID> owners) { throw new IllegalStateException("db down"); }
        });
        assertThat(mapper.toResponse(owner(), ProfileViewer.ANONYMOUS).profile().links()).isEmpty();
    }

    @Test void theCacheableBaseCarriesNoPrivateFieldAndIsAdaptedPerViewer() {
        mapper.setPrivateAccounts(privateOwner());
        UserResponse base = mapper.toPublicBase(owner());
        assertThat(base.email()).isNull();
        assertThat(base.role()).isNull();
        assertThat(base.profile().links()).hasSize(1);                             // not yet reduced: the cache is viewer-independent
        assertThat(mapper.applyPrivacy(base, ProfileViewer.ANONYMOUS).profile().links()).isEmpty();
        assertThat(mapper.applyPrivacy(base, new ProfileViewer(followerId, false)).profile().links()).hasSize(1);
    }
}
