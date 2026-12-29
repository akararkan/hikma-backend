package ak.dev.nibras.app.settings.safety.sanction;

import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.user.entity.User;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.lang.NonNull;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.util.List;
import java.util.Map;

/**
 * Enforces a {@link SanctionType#POSTING_RESTRICTION}: a restricted member can
 * still read, react, follow and save, but every request that publishes or edits
 * content — posts, stories, comments, research, questions, answers, messages,
 * topic proposals — is refused with 403 {@code ACCOUNT_RESTRICTED}.
 *
 * <p>One list of routes in one place, instead of a check in every service: a new
 * publishing endpoint must be added here. The check itself costs nothing — the
 * restriction is a column of the user the request already loaded.</p>
 */
@Component
public class PostingRestrictionGuard implements HandlerInterceptor {

    static final Map<String, List<String>> PUBLISHING_ROUTES = Map.of(
            "POST", List.of(
                    "/api/v1/posts",
                    "/api/v1/posts/{postId}/comments",
                    "/api/v1/posts/comments/{commentId}/replies",
                    "/api/v1/stories",
                    "/api/v1/researches",
                    "/api/v1/researches/{id}/publish",
                    "/api/v1/researches/{researchId}/comments",
                    "/api/v1/researches/{researchId}/comments/upload",
                    "/api/v1/questions",
                    "/api/v1/questions/{questionId}/answers",
                    "/api/v1/questions/{questionId}/answers/upload",
                    "/api/v1/questions/{questionId}/answers/{answerId}/reanswers",
                    "/api/v1/questions/{questionId}/answers/{answerId}/reanswers/upload",
                    "/api/v1/questions/{questionId}/answers/{answerId}/replies",
                    "/api/v1/questions/{questionId}/answers/{answerId}/replies/upload",
                    "/api/v1/conversations/{id}/messages",
                    "/api/v1/conversations/{id}/messages/upload",
                    "/api/v1/conversations/{id}/messages/schedule",
                    "/api/v1/topics/proposals"),
            "PATCH", List.of(
                    "/api/v1/posts/{id}",
                    "/api/v1/posts/comments/{commentId}",
                    "/api/v1/researches/{id}",
                    "/api/v1/researches/{researchId}/comments/{commentId}",
                    "/api/v1/questions/{questionId}",
                    "/api/v1/questions/{questionId}/answers/{answerId}",
                    "/api/v1/messages/{messageId}"));

    private final Map<String, List<PathPattern>> patterns;

    public PostingRestrictionGuard() {
        PathPatternParser parser = PathPatternParser.defaultInstance;
        this.patterns = Map.of(
                "POST", PUBLISHING_ROUTES.get("POST").stream().map(parser::parse).toList(),
                "PATCH", PUBLISHING_ROUTES.get("PATCH").stream().map(parser::parse).toList());
    }

    @Override
    public boolean preHandle(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
                             @NonNull Object handler) {
        if (!isPublishing(request.getMethod(), path(request))) return true;
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof User user && user.isPostingRestricted()) {
            throw new ForbiddenException("You cannot publish or send anything "
                    + SanctionPolicy.describeUntil(user.getPostingRestrictedUntil()) + ".", "ACCOUNT_RESTRICTED");
        }
        return true;
    }

    boolean isPublishing(String method, String path) {
        List<PathPattern> candidates = patterns.get(method);
        if (candidates == null) return false;
        var container = org.springframework.http.server.PathContainer.parsePath(path);
        return candidates.stream().anyMatch(p -> p.matches(container));
    }

    private static String path(HttpServletRequest request) {
        return ServletRequestPathUtils.hasParsedRequestPath(request)
                ? ServletRequestPathUtils.getParsedRequestPath(request).pathWithinApplication().value()
                : request.getRequestURI().substring(request.getContextPath().length());
    }
}
