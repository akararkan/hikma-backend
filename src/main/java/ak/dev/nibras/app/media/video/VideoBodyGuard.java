package ak.dev.nibras.app.media.video;

import org.apache.coyote.InputBuffer;
import org.apache.tomcat.util.net.ApplicationBufferHandler;

import java.io.IOException;
import java.util.function.LongSupplier;

/**
 * The byte-counting early abort (spec §3.2 "Legacy multipart endpoint … count bytes while streaming. Abort and discard as
 * soon as the limit is crossed"). It decorates the servlet container's request {@link InputBuffer}, so it sees every byte
 * the multipart parser reads — whichever controller the request is for and whether or not a {@code Content-Length} was
 * declared — without consuming anything itself.
 *
 * <p>The moment one VIDEO part (see {@link MultipartSniffer}) is larger than the limit, the next read throws
 * {@link VideoBodyTooLargeException}; the container stops reading, {@code VideoErrorAdvice} turns it into the 413
 * {@code VIDEO_TOO_LARGE} body, and the rest of the upload is never received (the connection is closed after the response).
 * Parts that are not videos are never limited here — their own limits still apply downstream.</p>
 */
final class VideoBodyGuard implements InputBuffer {

    private final InputBuffer delegate;
    private final MultipartSniffer sniffer;
    private final LongSupplier limit;            // read per chunk: a config change applies to the next upload
    private final java.util.function.Consumer<VideoRejectedException> onViolation;
    private final long declaredLength;
    private boolean tripped = false;

    VideoBodyGuard(InputBuffer delegate, String boundary, LongSupplier limit, long declaredLength,
                   java.util.function.Consumer<VideoRejectedException> onViolation) {
        this.delegate = delegate;
        this.sniffer = new MultipartSniffer(boundary);
        this.limit = limit;
        this.declaredLength = declaredLength;
        this.onViolation = onViolation;
    }

    @Override
    public int doRead(ApplicationBufferHandler handler) throws IOException {
        if (tripped) throw new VideoBodyTooLargeException(null);
        int n = delegate.doRead(handler);
        if (n > 0) {
            sniffer.feed(handler.getByteBuffer());
            long max = limit.getAsLong();
            long videoBytes = sniffer.largestVideoPartBytes();
            if (videoBytes > max) {
                tripped = true;
                VideoRejectedException rejected = VideoRejectedException.tooLarge(max, declaredLength > 0 ? Math.max(declaredLength, videoBytes) : videoBytes);
                onViolation.accept(rejected);
                throw new VideoBodyTooLargeException(rejected);
            }
        }
        return n;
    }

    @Override
    public int available() { return delegate.available(); }

    /** Thrown from inside the container's body read; carries the contract error as its cause. */
    static final class VideoBodyTooLargeException extends IOException {
        VideoBodyTooLargeException(VideoRejectedException cause) { super("video upload exceeds the size limit", cause); }
    }
}
