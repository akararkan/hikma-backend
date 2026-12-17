package ak.dev.nibras.app.realtime.ws;

import ak.dev.nibras.app.security.jwt.JwtTokenProvider;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import org.springframework.security.core.userdetails.UserDetailsService;

import java.lang.reflect.Type;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

/** Real WebSocket + STOMP round trip against the running application context. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.liquibase.enabled=false")
class StompEndToEndTest {

    @LocalServerPort int port;
    @Autowired JwtTokenProvider jwt;
    @Autowired StompPushService push;
    @MockitoBean UserDetailsService userDetailsService;

    private User user;
    private WebSocketStompClient client;

    @BeforeEach
    void setUp() {
        user = User.builder().id(UUID.randomUUID()).fname("Test").lname("User")
                .username("ws_test_user").email("ws-test@example.com")
                .role(Role.USER).isEnabled(true).build();
        when(userDetailsService.loadUserByUsername("ws-test@example.com")).thenReturn(user);
        client = new WebSocketStompClient(new StandardWebSocketClient());
        client.setMessageConverter(new JacksonJsonMessageConverter());
    }

    private StompSession connect(String bearer) throws Exception {
        StompHeaders connectHeaders = new StompHeaders();
        if (bearer != null) connectHeaders.add("Authorization", bearer);
        return client.connectAsync("ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(), connectHeaders,
                new StompSessionHandlerAdapter() { }).get(5, TimeUnit.SECONDS);
    }

    @Test
    void authenticatedUserReceivesItsOwnChatEvents() throws Exception {
        StompSession session = connect("Bearer " + jwt.generateAccessToken(user));
        BlockingQueue<Map<String, Object>> received = new LinkedBlockingQueue<>();
        session.subscribe("/user/queue/chat", new StompFrameHandler() {
            @Override public Type getPayloadType(StompHeaders h) { return Map.class; }
            @Override @SuppressWarnings("unchecked")
            public void handleFrame(StompHeaders h, Object payload) { received.add((Map<String, Object>) payload); }
        });
        Thread.sleep(500); // let the subscription register

        push.pushChat(user.getId(), "receipt.read", Map.of("conversationId", "c1"));
        push.pushChat(UUID.randomUUID(), "message.new", Map.of("x", 1)); // someone else — must not arrive

        Map<String, Object> msg = received.poll(5, TimeUnit.SECONDS);
        assertThat(msg).containsEntry("event", "receipt.read");
        assertThat(received.poll(1, TimeUnit.SECONDS)).isNull();
        session.disconnect();
    }

    @Test
    void connectWithoutTokenIsRejected() {
        assertThatThrownBy(() -> connect(null)).isNotNull();
    }

    @Test
    void connectWithGarbageTokenIsRejected() {
        assertThatThrownBy(() -> connect("Bearer not-a-jwt")).isNotNull();
    }

    @Test
    void refreshTokenCannotOpenASession() {
        assertThatThrownBy(() -> connect("Bearer " + jwt.generateRefreshToken(user))).isNotNull();
    }

    @Test
    void subscribingOutsideUserQueuesIsRefused() throws Exception {
        StompSession session = connect("Bearer " + jwt.generateAccessToken(user));
        session.subscribe("/queue/chat", new StompFrameHandler() {
            @Override public Type getPayloadType(StompHeaders h) { return Map.class; }
            @Override public void handleFrame(StompHeaders h, Object p) { }
        });
        // The broker closes the session on a refused SUBSCRIBE.
        Thread.sleep(1500);
        assertThat(session.isConnected()).isFalse();
    }
}
