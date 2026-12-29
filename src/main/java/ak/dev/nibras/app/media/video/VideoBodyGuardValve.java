package ak.dev.nibras.app.media.video;

import jakarta.servlet.ServletException;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;

import java.io.IOException;
import java.util.Locale;

/**
 * Installs {@link VideoBodyGuard} on every multipart POST/PUT before any servlet, filter or parser touches the body. A
 * Tomcat valve (not a servlet filter) because the container's multipart parser reads the connector's buffer directly and
 * would bypass a request wrapper.
 */
public class VideoBodyGuardValve extends ValveBase {

    /** Request attribute carrying the contract error, for {@code VideoErrorAdvice} if the container drops the cause chain. */
    public static final String VIOLATION_ATTR = "nibras.video.bodyTooLarge";

    private final VideoProperties props;

    public VideoBodyGuardValve(VideoProperties props) {
        super(true);
        this.props = props;
    }

    @Override
    public void invoke(Request request, Response response) throws IOException, ServletException {
        try {
            install(request);
        } catch (RuntimeException e) {
            // never let the guard itself break an upload: worst case the exact post-parse check still applies
        }
        getNext().invoke(request, response);
    }

    private void install(Request request) {
        if (!props.getLimits().isEnforce()) return;
        String m = request.getMethod();
        if (!("POST".equals(m) || "PUT".equals(m))) return;
        String ct = request.getContentType();
        if (ct == null || !ct.toLowerCase(Locale.ROOT).startsWith("multipart/")) return;
        String boundary = MultipartSniffer.boundaryOf(ct);
        if (boundary == null || boundary.isEmpty()) return;
        org.apache.coyote.Request coyote = request.getCoyoteRequest();
        if (coyote.getInputBuffer() == null) return;
        coyote.setInputBuffer(new VideoBodyGuard(coyote.getInputBuffer(), boundary, props::largestUploadBytes,
                request.getContentLengthLong(), v -> request.setAttribute(VIOLATION_ATTR, v)));
    }
}
