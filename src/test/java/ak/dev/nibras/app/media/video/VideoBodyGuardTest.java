package ak.dev.nibras.app.media.video;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The stream-level early abort, exercised twice: the sniffer on its own (chunk-split delimiters, per-part counting) and the
 * whole mechanism on a REAL embedded Tomcat — a valve, the container's own multipart parser, and a socket client that
 * streams a 200 MB "video" and must be cut off after roughly the limit, with no {@code X-Upload-Kind} header anywhere.
 */
class VideoBodyGuardTest {

    private static final String B = "----nibrasBoundary7MA4YWxk";

    // ── sniffer ──────────────────────────────────────────────────────────────

    private static byte[] part(String headers, int bytes, boolean first) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try {
            o.write(((first ? "" : "\r\n") + "--" + B + "\r\n" + headers + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            o.write(new byte[bytes]);
        } catch (IOException e) { throw new AssertionError(e); }
        return o.toByteArray();
    }

    private static byte[] body(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.writeBytes(p);
        o.writeBytes(("\r\n--" + B + "--\r\n").getBytes(StandardCharsets.ISO_8859_1));
        return o.toByteArray();
    }

    private static final String VIDEO_HDR = "Content-Disposition: form-data; name=\"files\"; filename=\"clip.bin\"\r\nContent-Type: video/mp4";
    private static final String VIDEO_BY_EXT = "Content-Disposition: form-data; name=\"files\"; filename=\"holiday.MOV\"\r\nContent-Type: application/octet-stream";
    private static final String IMAGE_HDR = "Content-Disposition: form-data; name=\"files\"; filename=\"p.jpg\"\r\nContent-Type: image/jpeg";
    private static final String FIELD_HDR = "Content-Disposition: form-data; name=\"caption\"";

    @Test
    void boundaryIsParsedQuotedAndUnquoted() {
        assertEquals("abc", MultipartSniffer.boundaryOf("multipart/form-data; boundary=abc"));
        assertEquals("a b", MultipartSniffer.boundaryOf("multipart/form-data; boundary=\"a b\"; charset=x"));
        assertNull(MultipartSniffer.boundaryOf("application/json"));
    }

    @Test
    void videoIsRecognisedByContentTypeAndByExtension_imageIsNot() {
        for (String h : new String[]{VIDEO_HDR, VIDEO_BY_EXT}) {
            MultipartSniffer s = new MultipartSniffer(B);
            byte[] b = body(part(FIELD_HDR, 10, true), part(h, 5000, false));
            s.feed(b, 0, b.length);
            assertTrue(s.videoSeen(), h);
            assertEquals(5000, s.largestVideoPartBytes(), h);
        }
        MultipartSniffer img = new MultipartSniffer(B);
        byte[] b = body(part(IMAGE_HDR, 9000, true));
        img.feed(b, 0, b.length);
        assertFalse(img.videoSeen());
        assertEquals(0, img.largestVideoPartBytes());
    }

    @Test
    void countsPerPart_notPerRequest() {
        MultipartSniffer s = new MultipartSniffer(B);
        byte[] b = body(part(IMAGE_HDR, 40_000, true), part(VIDEO_HDR, 7_000, false), part(IMAGE_HDR, 60_000, false));
        s.feed(b, 0, b.length);
        assertEquals(7_000, s.largestVideoPartBytes(), "the photos around a small video must not count against it");
    }

    @Test
    void chunkBoundariesCannotHideAVideoOrSplitTheCount() {
        byte[] b = body(part(FIELD_HDR, 3, true), part(VIDEO_HDR, 20_000, false), part(IMAGE_HDR, 100, false));
        for (int chunk : new int[]{1, 2, 7, 64, 1000}) {
            MultipartSniffer s = new MultipartSniffer(B);
            for (int i = 0; i < b.length; i += chunk) s.feed(b, i, Math.min(chunk, b.length - i));
            assertTrue(s.videoSeen(), "chunk=" + chunk);
            assertEquals(20_000, s.largestVideoPartBytes(), "chunk=" + chunk);
        }
    }

    // ── a real Tomcat ────────────────────────────────────────────────────────

    @TempDir Path tmp;
    private Tomcat tomcat;
    private VideoProperties props;
    private final AtomicLong partsSeenBytes = new AtomicLong();
    private volatile String servletOutcome;
    private static final int CLAMP = 64 * 1024;
    /** The most a client can have in flight (its send buffer + the server's receive buffer + the response side) — a few windows, never MBs. */
    private static final long IN_FLIGHT_SLACK = 4L * 1024 * 1024;

    /**
     * The servlet runs on a Tomcat thread: the client can return (reset / EOF) before that thread has recorded its outcome, so
     * asserting straight after {@code post()} raced with it under load. Wait, bounded, for the outcome instead of sampling it.
     */
    private String awaitOutcome() throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while (servletOutcome == null && System.nanoTime() < deadline) Thread.sleep(5);
        return servletOutcome;
    }

    @BeforeEach
    void start() throws Exception {
        props = VideoProperties.defaults();
        tomcat = new Tomcat();
        tomcat.setBaseDir(tmp.toString());
        tomcat.setPort(0);
        // Fixed, small socket buffers: with kernel auto-tuning a client could park many MB in loopback buffers before the
        // server thread is even scheduled (that is what made the "~limit bytes sent" assertions load-dependent). With a fixed
        // 64 KiB window the amount a client can run ahead of the server is bounded by construction, not by timing.
        tomcat.getConnector().setProperty("socket.rxBufSize", String.valueOf(CLAMP));
        tomcat.getConnector().setProperty("socket.txBufSize", String.valueOf(CLAMP));
        Context ctx = tomcat.addContext("", tmp.toString());
        ctx.getPipeline().addValve(new VideoBodyGuardValve(props));
        var w = Tomcat.addServlet(ctx, "up", new HttpServlet() {
            @Override protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                try {
                    long total = 0;
                    for (Part p : req.getParts()) total += p.getSize();
                    partsSeenBytes.set(total);
                    servletOutcome = "OK";
                    resp.setStatus(200);
                    resp.getWriter().write("{\"parts\":" + req.getParts().size() + "}");
                } catch (Exception e) {
                    // what VideoErrorAdvice does in the real app
                    Object v = req.getAttribute(VideoBodyGuardValve.VIOLATION_ATTR);
                    servletOutcome = v instanceof VideoRejectedException ? "REJECTED" : "ERROR:" + e;
                    resp.setStatus(v instanceof VideoRejectedException r ? r.videoCode().status().value() : 400);
                    resp.setHeader("Connection", "close");
                    resp.getWriter().write(v instanceof VideoRejectedException r ? "{\"error\":{\"code\":\"" + r.videoCode().name() + "\"}}" : "{}");
                }
            }
        });
        w.setMultipartConfigElement(new MultipartConfigElement(tmp.toString(), -1, -1, 1 << 20));
        ctx.addServletMappingDecoded("/upload", "up");
        tomcat.start();
    }

    @AfterEach
    void stop() throws Exception { tomcat.stop(); tomcat.destroy(); }

    private int port() { return tomcat.getConnector().getLocalPort(); }

    private record Result(String response, long bytesSent, boolean writeFailed) {}

    /** Streams a multipart body of the given parts (each: headers + size) over a raw socket; NO X-Upload-Kind header. */
    private Result post(long videoOrImageBytes, String partHeaders, boolean withCaptionFirst) throws Exception {
        byte[] head = ((withCaptionFirst ? "--" + B + "\r\n" + FIELD_HDR + "\r\n\r\nhello\r\n" : "")
                + "--" + B + "\r\n" + partHeaders + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1);
        byte[] tail = ("\r\n--" + B + "--\r\n").getBytes(StandardCharsets.ISO_8859_1);
        long len = head.length + videoOrImageBytes + tail.length;
        servletOutcome = null;
        partsSeenBytes.set(0);
        try (Socket s = new Socket()) {
            s.setSendBufferSize(CLAMP);
            s.setReceiveBufferSize(CLAMP);
            s.connect(new java.net.InetSocketAddress("127.0.0.1", port()), 10_000);
            s.setSoTimeout(60_000);
            OutputStream out = s.getOutputStream();
            out.write(("POST /upload HTTP/1.1\r\nHost: x\r\nContent-Type: multipart/form-data; boundary=" + B
                    + "\r\nContent-Length: " + len + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            long sent = 0;
            boolean failed = false;
            try {
                out.write(head); sent += head.length;
                byte[] chunk = new byte[64 * 1024];
                for (long left = videoOrImageBytes; left > 0; ) {
                    int n = (int) Math.min(chunk.length, left);
                    out.write(chunk, 0, n); sent += n; left -= n;
                }
                out.write(tail); sent += tail.length;
                out.flush();
            } catch (IOException e) { failed = true; }          // the server stopped reading: the point of the guard
            String resp = "";
            try {
                InputStream in = s.getInputStream();
                resp = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
            } catch (IOException ignored) { /* reset after the response: fine */ }
            awaitOutcome();                                   // the servlet thread finishes independently of the client
            return new Result(resp, sent, failed);
        }
    }

    @Test
    void a200MbVideoIsCutOffAfterAboutTheLimit_withoutAnyHint_header() throws Exception {
        long limit = props.getLimits().getMaxUploadBytes();
        Result r = post(200L * 1024 * 1024, VIDEO_HDR, true);
        assertTrue(r.bytesSent() < limit + IN_FLIGHT_SLACK,
                "the client should only get ~limit bytes out before the server stops reading, got " + r.bytesSent());
        assertEquals("REJECTED", servletOutcome);
        assertTrue(r.response().isEmpty() || r.response().contains("413"), "413 if the response reaches the client: " + r.response());
    }

    @Test
    void anExtensionOnlyVideoIsCaughtToo() throws Exception {
        props.getLimits().setMaxUploadBytes(2 * 1024 * 1024L);
        Result r = post(60L * 1024 * 1024, VIDEO_BY_EXT, false);
        assertTrue(r.bytesSent() < 2L * 1024 * 1024 + IN_FLIGHT_SLACK, "sent " + r.bytesSent());
        assertEquals("REJECTED", servletOutcome);
    }

    @Test
    void aVideoExactlyAtTheLimitIsAccepted_andOneByteMoreIsNot() throws Exception {
        props.getLimits().setMaxUploadBytes(3L * 1024 * 1024);
        Result ok = post(3L * 1024 * 1024, VIDEO_HDR, true);
        assertEquals("OK", servletOutcome, ok.response());
        assertTrue(ok.response().contains("200"), ok.response());
        post(3L * 1024 * 1024 + 1, VIDEO_HDR, true);
        assertEquals("REJECTED", servletOutcome);
    }

    @Test
    void aBigNonVideoUploadIsNotTouched() throws Exception {
        Result r = post(45L * 1024 * 1024, IMAGE_HDR, true);        // above the 30 MiB video limit, but an image part
        assertEquals("OK", servletOutcome, r.response());
        assertFalse(r.writeFailed());
        assertTrue(partsSeenBytes.get() >= 45L * 1024 * 1024);
    }

    @Test
    void whenEnforcementIsOffTheGuardStandsDown() throws Exception {
        props.getLimits().setEnforce(false);
        props.getLimits().setMaxUploadBytes(1024 * 1024L);
        Result r = post(5L * 1024 * 1024, VIDEO_HDR, true);
        assertEquals("OK", servletOutcome, r.response());
    }
}
