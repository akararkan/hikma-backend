package ak.dev.nibras.app.media.video;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Layer 1 of the legacy-multipart enforcement (spec §3.2): a request that declares {@code X-Upload-Kind: video} and a
 * {@code Content-Length} already larger than the video limit plus multipart overhead is answered 413 {@code VIDEO_TOO_LARGE}
 * <b>without reading the body</b>.
 *
 * <p>Why a hint header: a multipart body does not reveal whether a part is a video until it has been parsed, and the global
 * multipart ceiling has to stay high for other media. The first-party clients know they are sending a video and say so;
 * a client that does not (or lies) is still caught by the exact post-parse check in {@code MediaIngestService}, which is the
 * authoritative one. The reverse proxy / CDN body limit should sit slightly above the application limit (see the runbook) so
 * this answer, not a bare proxy error, reaches the user.</p>
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class VideoUploadSizeFilter extends OncePerRequestFilter {

    public static final String KIND_HEADER = "X-Upload-Kind";

    private final VideoProperties props;
    private final ObjectMapper mapper;

    public VideoUploadSizeFilter(VideoProperties props, ObjectMapper mapper) { this.props = props; this.mapper = mapper; }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!props.getLimits().isEnforce()) return true;
        String m = request.getMethod();
        if (!("POST".equals(m) || "PUT".equals(m))) return true;
        String ct = request.getContentType();
        return ct == null || !ct.toLowerCase(Locale.ROOT).startsWith("multipart/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        String kind = request.getHeader(KIND_HEADER);
        long declared = request.getContentLengthLong();
        if (kind != null && kind.equalsIgnoreCase("video") && declared > 0) {
            long max = props.getLimits().getMaxUploadBytes();
            if (declared > max + props.getLimits().getMultipartOverheadBytes()) {
                log.warn("[VIDEO] {} {} refused up front: Content-Length {} exceeds {} (+{} overhead)", request.getMethod(),
                        request.getRequestURI(), declared, max, props.getLimits().getMultipartOverheadBytes());
                VideoRejectedException ex = VideoRejectedException.tooLarge(max, declared);
                response.setStatus(ex.videoCode().status().value());
                response.setContentType("application/json");
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.setHeader("Connection", "close");
                response.getWriter().write(mapper.writeValueAsString(ex.body(request.getHeader("Accept-Language"))));
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
