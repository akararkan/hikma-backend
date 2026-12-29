package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.privacy.PrivateAccounts;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The account-level rule behind highlights and story reads: suspended, blocked and private-not-followed authors are closed. */
class StoryReadGateTest {

    final UserRepository users = mock(UserRepository.class);
    final UserBlockRepository blocks = mock(UserBlockRepository.class);
    final StoryReadGate gate = new StoryReadGate(users, blocks);
    final UUID author = UUID.randomUUID(), viewer = UUID.randomUUID();

    User account(LocalDateTime suspendedUntil) {
        return User.builder().id(author).username("a").email("a@example.test").password("x").fname("A").lname("B").suspendedUntil(suspendedUntil).build();
    }

    @Test void aPlainPublicAuthorIsReadableByAnyoneWithoutBlocks() {
        when(users.findActiveById(author)).thenReturn(Optional.of(account(null)));
        assertThat(gate.authorReadable(author, viewer)).isTrue();
        assertThat(gate.authorReadable(author, null)).isTrue();
    }

    @Test void theAuthorAlwaysReadsTheirOwnShelfWithoutAnyLookup() {
        assertThat(gate.authorReadable(author, author)).isTrue();
        verify(users, never()).findActiveById(any());
    }

    @Test void aSuspendedMissingOrDeletedAuthorIsClosed() {
        when(users.findActiveById(author)).thenReturn(Optional.of(account(LocalDateTime.now().plusDays(2))));
        assertThat(gate.authorReadable(author, viewer)).isFalse();
        when(users.findActiveById(author)).thenReturn(Optional.empty());
        assertThat(gate.authorReadable(author, viewer)).isFalse();
        assertThat(gate.authorReadable(null, viewer)).isFalse();
    }

    @Test void aBlockInEitherDirectionClosesTheShelf() {
        when(users.findActiveById(author)).thenReturn(Optional.of(account(null)));
        when(blocks.isBlockedBetween(author, viewer)).thenReturn(true);
        assertThat(gate.authorReadable(author, viewer)).isFalse();
    }

    @Test void aPrivateAuthorIsClosedToAnonymousAndNonFollowers() {
        when(users.findActiveById(author)).thenReturn(Optional.of(account(null)));
        gate.setPrivateAccounts(new PrivateAccounts() {
            public boolean isPrivate(UUID id) { return true; }
            public Set<UUID> privateAmong(Collection<UUID> ids) { return Set.copyOf(ids); }
            public Set<UUID> hiddenFor(UUID v, Collection<UUID> owners) { return Set.copyOf(owners); }
        });
        assertThat(gate.authorReadable(author, viewer)).isFalse();
        assertThat(gate.authorReadable(author, null)).isFalse();
    }

    @Test void anyFailureClosesTheShelf() {
        when(users.findActiveById(author)).thenThrow(new IllegalStateException("db down"));
        assertThat(gate.authorReadable(author, viewer)).isFalse();
    }
}
