package ak.dev.nibras.app.chat.links;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;

/** Fetches ONE page from an address the SSRF guard already vetted. Redirects are NOT followed here. */
public interface PageFetcher {

    record Page(int status, String location, String contentType, byte[] body) {}

    Page fetch(URI uri, InetAddress vettedAddress) throws IOException;
}
