package ak.dev.nibras.app.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.Locale;

/**
 * Adds {@code Server-Timing: app;dur=<ms>} to every API response, next to the {@code X-Request-Id} that
 * {@link RequestIdFilter} already sets. The clients log it beside their own wall-clock time, so "slow" can be split
 * into server time and network time (perf brief §5.3). The value is only a duration: no names, ids or data.
 *
 * <p>The header has to be written before the response is committed, so it is added lazily at the moment the body (or
 * an error / redirect / flush) starts — that is when the handler has finished its work. {@code dur} therefore means
 * "time until the response started", which is the server's processing time. Streaming responses (SSE, media) get the
 * time to first byte, never the stream length.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class ServerTimingFilter extends OncePerRequestFilter {

    public static final String HEADER = "Server-Timing";

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri == null || !uri.startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
                                    @NonNull FilterChain chain) throws ServletException, IOException {
        long t0 = System.nanoTime();
        TimingResponse wrapped = new TimingResponse(response, t0);
        try {
            chain.doFilter(request, wrapped);
        } finally {
            wrapped.stamp();      // responses without a body (204, 304, errors committed by the container)
        }
    }

    /** Stamps the header once, right before the response starts. */
    static final class TimingResponse extends HttpServletResponseWrapper {
        private final long t0;
        private boolean stamped;

        TimingResponse(HttpServletResponse response, long t0) { super(response); this.t0 = t0; }

        void stamp() {
            if (stamped || isCommitted()) return;
            stamped = true;
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            super.setHeader(HEADER, String.format(Locale.ROOT, "app;dur=%.1f", ms));
        }

        @Override public ServletOutputStream getOutputStream() throws IOException { stamp(); return super.getOutputStream(); }
        @Override public PrintWriter getWriter() throws IOException { stamp(); return super.getWriter(); }
        @Override public void flushBuffer() throws IOException { stamp(); super.flushBuffer(); }
        @Override public void sendError(int sc) throws IOException { stamp(); super.sendError(sc); }
        @Override public void sendError(int sc, String msg) throws IOException { stamp(); super.sendError(sc, msg); }
        @Override public void sendRedirect(String location) throws IOException { stamp(); super.sendRedirect(location); }
    }
}
