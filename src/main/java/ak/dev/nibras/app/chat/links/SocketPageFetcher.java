package ak.dev.nibras.app.chat.links;

import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * A deliberately tiny HTTP/1.1 client for link previews. It connects to the address {@link UrlSafetyGuard} already
 * vetted — it never resolves the host name itself — which is what defeats DNS rebinding (the name could resolve to
 * a public address for the check and an internal one a moment later). TLS uses the original host name for SNI and
 * for certificate verification.
 *
 * <p>Bounded in every direction: connect + read timeouts, a hard cap on header size and on body bytes, and
 * {@code Accept-Encoding: identity} so a compressed bomb is never inflated.</p>
 */
@Component
public class SocketPageFetcher implements PageFetcher {

    private final ChatMediaProperties props;

    public SocketPageFetcher(ChatMediaProperties props) { this.props = props; }

    @Override
    public Page fetch(URI uri, InetAddress vetted) throws IOException {
        ChatMediaProperties.LinkPreview cfg = props.getLinkPreview();
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        int port = uri.getPort() >= 0 ? uri.getPort() : (https ? 443 : 80);
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();

        Socket plain = new Socket();
        try {
            plain.connect(new InetSocketAddress(vetted, port), cfg.getConnectTimeoutMs());
            plain.setSoTimeout(cfg.getReadTimeoutMs());
            Socket s = plain;
            if (https) {
                SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(plain, uri.getHost(), port, true);
                SSLParameters p = ssl.getSSLParameters();
                p.setEndpointIdentificationAlgorithm("HTTPS");          // verify the certificate against the host name
                ssl.setSSLParameters(p);
                ssl.startHandshake();
                s = ssl;
            }
            String host = uri.getHost() + ((uri.getPort() >= 0 && uri.getPort() != (https ? 443 : 80)) ? ":" + uri.getPort() : "");
            String req = "GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nUser-Agent: " + cfg.getUserAgent()
                    + "\r\nAccept: text/html,application/xhtml+xml\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n";
            OutputStream out = s.getOutputStream();
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return read(s.getInputStream(), cfg.getMaxBytes());
        } finally {
            try { plain.close(); } catch (IOException ignored) { /* closing */ }
        }
    }

    static Page read(InputStream in, long maxBytes) throws IOException {
        // header block, capped at 16 KiB
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int state = 0, b;
        while ((b = in.read()) >= 0) {
            head.write(b);
            if (head.size() > 16 * 1024) throw new IOException("headers too large");
            state = (b == '\r' && (state == 0 || state == 2)) ? state + 1 : (b == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
            if (state == 4) break;
        }
        String[] lines = head.toString(StandardCharsets.ISO_8859_1).split("\r\n");
        if (lines.length == 0 || !lines[0].startsWith("HTTP/")) throw new IOException("bad response");
        int status;
        try { status = Integer.parseInt(lines[0].split(" ")[1]); } catch (RuntimeException e) { throw new IOException("bad status"); }
        String location = null, contentType = null, transfer = null;
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c < 0) continue;
            String k = lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT), v = lines[i].substring(c + 1).trim();
            switch (k) {
                case "location" -> location = v;
                case "content-type" -> contentType = v;
                case "transfer-encoding" -> transfer = v.toLowerCase(Locale.ROOT);
                default -> { }
            }
        }
        if (status >= 300 && status < 400) return new Page(status, location, contentType, new byte[0]);
        byte[] body = transfer != null && transfer.contains("chunked") ? readChunked(in, maxBytes) : readCapped(in, maxBytes);
        return new Page(status, location, contentType, body);
    }

    private static byte[] readCapped(InputStream in, long max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (out.size() + n > max) { out.write(buf, 0, (int) (max - out.size())); break; }    // enough for a head; stop reading
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static byte[] readChunked(InputStream in, long max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (out.size() < max) {
            String line = readLine(in);
            if (line == null) break;
            int semi = line.indexOf(';');
            int size;
            try { size = Integer.parseInt((semi >= 0 ? line.substring(0, semi) : line).trim(), 16); } catch (NumberFormatException e) { throw new IOException("bad chunk"); }
            if (size == 0) break;
            byte[] chunk = in.readNBytes((int) Math.min(size, max - out.size()));
            out.write(chunk);
            if (chunk.length < size) break;
            readLine(in);
        }
        return out.toByteArray();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') return sb.toString().replace("\r", "");
            if (sb.length() > 64) throw new IOException("line too long");
            sb.append((char) c);
        }
        return sb.length() == 0 ? null : sb.toString();
    }
}
