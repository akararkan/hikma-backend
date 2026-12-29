package ak.dev.nibras.app.realtime.ticket;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** One-time realtime tickets (nibras-mobile docs/chat/BRIEF.md §15.2). */
class RealtimeTicketServiceTest {

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> ops = mock(ValueOperations.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final RealtimeTicketService svc;

    RealtimeTicketServiceTest() {
        when(redis.opsForValue()).thenReturn(ops);
        svc = new RealtimeTicketService(redis);
    }

    @Test
    void issue_storesOnlyTheHash_for30Seconds() {
        UUID user = UUID.randomUUID();
        String ticket = svc.issue(user);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(ops).set(key.capture(), eq(user.toString()), eq(Duration.ofSeconds(30)));
        assertThat(ticket).hasSizeGreaterThanOrEqualTo(43);
        assertThat(key.getValue()).startsWith("rt:ticket:").doesNotContain(ticket);
        assertThat(key.getValue()).isEqualTo("rt:ticket:" + RealtimeTicketService.hash(ticket));
    }

    @Test
    void tickets_areRandom() {
        assertThat(svc.issue(UUID.randomUUID())).isNotEqualTo(svc.issue(UUID.randomUUID()));
    }

    @Test
    void redeem_isOneShot_viaGetAndDelete() {
        UUID user = UUID.randomUUID();
        String ticket = "a".repeat(43);
        when(ops.getAndDelete("rt:ticket:" + RealtimeTicketService.hash(ticket))).thenReturn(user.toString()).thenReturn(null);
        assertThat(svc.redeem(ticket)).isEqualTo(user);
        assertThat(svc.redeem(ticket)).isNull();
    }

    @Test
    void redeem_rejectsJunkWithoutTouchingRedis() {
        assertThat(svc.redeem(null)).isNull();
        assertThat(svc.redeem("short")).isNull();
        assertThat(svc.redeem("x".repeat(65))).isNull();
        verify(ops, never()).getAndDelete(anyString());
    }

    @Test
    void redeem_ignoresACorruptStoredValue() {
        String ticket = "b".repeat(43);
        when(ops.getAndDelete(anyString())).thenReturn("not-a-uuid");
        assertThat(svc.redeem(ticket)).isNull();
    }
}
