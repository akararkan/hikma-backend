package ak.dev.nibras.app.chat.extras;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.ErrorMessageLocalizer;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * BF1: translates the {@code message} of chat / group / location error responses into the caller's language
 * ({@code X-App-Language} header, else {@code ?lang=}, else {@code Accept-Language}) using {@link ChatErrorTexts}.
 * The {@code errorCode} and {@code details} (incl. {@code i18nKey}) are never touched. Only chat routes are affected.
 */
@Component
public class ChatErrorLocalizer implements ErrorMessageLocalizer {

    /** Route prefixes owned by the chat module. */
    static final List<String> PREFIXES = List.of(
            "/api/v1/chat", "/api/v1/conversations", "/api/v1/message-requests", "/api/v1/group-invitations",
            "/api/v1/group-invites", "/api/v1/live-locations", "/api/v1/messages");

    private final ChatExtrasProperties props;

    public ChatErrorLocalizer(ChatExtrasProperties props) { this.props = props; }

    @Override
    public Optional<String> localize(AppException ex, HttpServletRequest request) {
        if (!props.getErrors().isLocalize() || ex == null || request == null) return Optional.empty();
        String uri = request.getRequestURI();
        if (uri == null || PREFIXES.stream().noneMatch(uri::startsWith)) return Optional.empty();
        return Optional.ofNullable(ChatErrorTexts.translate(ex.getMessage(), ex.getErrorCode(), language(request)));
    }

    static String language(HttpServletRequest request) {
        String h = request.getHeader("X-App-Language");
        if (h != null && !h.isBlank()) return h;
        String q = request.getParameter("lang");
        if (q != null && !q.isBlank()) return q;
        return request.getHeader("Accept-Language");
    }
}
