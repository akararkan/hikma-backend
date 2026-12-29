package ak.dev.nibras.app.media.video;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

import java.nio.charset.StandardCharsets;

/**
 * Renders {@link VideoRejectedException} as the stable contract body of spec §3.3.
 *
 * <p>A {@link HandlerExceptionResolver} rather than an {@code @ExceptionHandler}, for one reason: the multipart size
 * filter raises its exception from inside the servlet's multipart parse, where Spring wraps it in a
 * {@code MultipartException}. A resolver can look through the cause chain and — crucially — return {@code null} for
 * everything that is not ours, leaving {@code GlobalExceptionHandler} (and its {@code MaxUploadSizeExceededException}
 * handling) completely untouched. Highest precedence, so the generic envelope never replaces the contract body.</p>
 */
@Slf4j
@Component
public class VideoErrorAdvice implements HandlerExceptionResolver, Ordered {

    private final ObjectMapper mapper;

    public VideoErrorAdvice(ObjectMapper mapper) { this.mapper = mapper; }

    @Override
    public int getOrder() { return Ordered.HIGHEST_PRECEDENCE; }

    @Override
    public ModelAndView resolveException(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        VideoRejectedException v = find(ex);
        if (v == null && request.getAttribute(VideoBodyGuardValve.VIOLATION_ATTR) instanceof VideoRejectedException guard
                && ex instanceof org.springframework.web.multipart.MultipartException) {
            v = guard;           // the container wrapped/dropped our cause; the guard left the contract error on the request
        }
        if (v == null) return null;
        try {
            log.warn("[VIDEO] rejected {} {} → {} (max={}, got={})", request.getMethod(), request.getRequestURI(),
                    v.videoCode(), v.maxBytes(), v.receivedBytes());
            response.setStatus(v.videoCode().status().value());
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setHeader("Connection", "close");       // the rest of an aborted upload is not worth draining
            response.getWriter().write(mapper.writeValueAsString(v.body(request.getHeader("Accept-Language"))));
            response.getWriter().flush();
            return new ModelAndView();      // handled: no view, no further resolvers
        } catch (Exception writeFailure) {
            log.warn("[VIDEO] could not write the rejection body: {}", writeFailure.getMessage());
            return null;
        }
    }

    static VideoRejectedException find(Throwable ex) {
        int guard = 0;
        for (Throwable t = ex; t != null && guard++ < 12; t = t.getCause()) {
            if (t instanceof VideoRejectedException v) return v;
        }
        return null;
    }
}
