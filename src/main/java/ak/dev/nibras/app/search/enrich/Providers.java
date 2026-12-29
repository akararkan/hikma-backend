package ak.dev.nibras.app.search.enrich;

import java.util.List;

/** Pluggable OCR / ASR engines and the source of frames (spec §5.2). Defaults are DISABLED: nothing here claims to work until it is measured. */
public final class Providers {

    private Providers() { }

    public record OcrResult(String text, double confidence) { }

    public record AsrResult(String text, double confidence, String language) { }

    public interface OcrProvider {
        String name();
        /** False when the engine is not installed / configured — the layer is then simply absent (search works from caption and tags). */
        boolean available();
        /** @param languageHint a tesseract-style language code, e.g. {@code eng}; null for the engine default */
        OcrResult recognize(byte[] image, String languageHint) throws Exception;
    }

    public interface AsrProvider {
        String name();
        boolean available();
        AsrResult transcribe(byte[] audio, String languageHint) throws Exception;
    }

    /** Where frames and audio come from: the moderation / proxy rendition of the media (cheap to decode), capped per video. */
    public interface MediaSource {
        /** Up to {@code max} keyframes as encoded images (always including the poster and the first seconds). */
        List<byte[]> frames(String contentType, java.util.UUID contentId, int max) throws Exception;
        /** The audio track as WAV/MP3 bytes, or null when there is none. */
        byte[] audio(String contentType, java.util.UUID contentId) throws Exception;
    }

    public static final class NoOpOcr implements OcrProvider {
        public String name() { return "none"; }
        public boolean available() { return false; }
        public OcrResult recognize(byte[] image, String languageHint) { throw new UnsupportedOperationException("no OCR engine configured"); }
    }

    public static final class NoOpAsr implements AsrProvider {
        public String name() { return "none"; }
        public boolean available() { return false; }
        public AsrResult transcribe(byte[] audio, String languageHint) { throw new UnsupportedOperationException("no ASR engine installed"); }
    }

    /** The default media source: nothing. The hook to the real renditions is documented in docs/search/TAG_SEARCH.md. */
    public static final class NoMediaSource implements MediaSource {
        public List<byte[]> frames(String contentType, java.util.UUID contentId, int max) { return List.of(); }
        public byte[] audio(String contentType, java.util.UUID contentId) { return null; }
    }
}
