package ak.dev.nibras.app.chat.dto.response;

import java.util.UUID;

/** Outbound attachment reference. {@code url}/{@code thumbnailUrl} resolve through
 *  the media proxy so the client renders without extra round-trips.
 *
 *  <p>BF1 (additive): {@code attachmentId} addresses the {@code chat_attachments} row (voice "heard", signed URL,
 *  view-once open); {@code state} is the attachment's life-cycle state when the server knows it (READY, DELETED,
 *  BLOCKED — null for legacy references); {@code viewOnce} marks a view-once photo or voice message, whose
 *  {@code storageKey}/{@code url}/{@code thumbnail*} are ALWAYS null — open it through
 *  {@code POST /api/v1/chat/attachments/{attachmentId}/view-once/open}; {@code viewOnceStatus} is the caller's view of
 *  it: {@code AVAILABLE} | {@code OPENED} | {@code EXPIRED} for a recipient, {@code SENT} | {@code OPENED} for the
 *  sender (OPENED = at least one recipient opened it).</p> */
public record MediaRefResponse(
        String kind,
        String storageKey,
        String url,
        String thumbnailKey,
        String thumbnailUrl,
        String mime,
        Long bytes,
        Integer width,
        Integer height,
        Integer durationMs,
        String waveform,
        String fileName,
        String altText,
        UUID attachmentId,
        String state,
        Boolean viewOnce,
        String viewOnceStatus,
        /** BF3: optimized image variants of a chat photo ({@code optMediumWebp}, {@code optThumb2xAvif}, …) → short-lived
         *  signed URLs issued for this member only. Null unless the image pipeline is ACTIVE and the photo's FAST lane
         *  finished; never present on view-once, deleted or blocked media. */
        java.util.Map<String, String> variants,
        /** BF3: ThumbHash (base64) painted before any byte arrives; null when the worker produced none. */
        String thumbhash,
        /** BF3: dominant colour ({@code #rrggbb}) for the frame behind the placeholder. */
        String dominantColor
) {
    /** Source-compatible constructor for call sites that predate the BF3 fields. */
    public MediaRefResponse(String kind, String storageKey, String url, String thumbnailKey, String thumbnailUrl,
                            String mime, Long bytes, Integer width, Integer height, Integer durationMs,
                            String waveform, String fileName, String altText, UUID attachmentId, String state,
                            Boolean viewOnce, String viewOnceStatus) {
        this(kind, storageKey, url, thumbnailKey, thumbnailUrl, mime, bytes, width, height, durationMs, waveform,
                fileName, altText, attachmentId, state, viewOnce, viewOnceStatus, null, null, null);
    }

    /** Source-compatible constructor for call sites that predate the BF1 fields. */
    public MediaRefResponse(String kind, String storageKey, String url, String thumbnailKey, String thumbnailUrl,
                            String mime, Long bytes, Integer width, Integer height, Integer durationMs,
                            String waveform, String fileName, String altText) {
        this(kind, storageKey, url, thumbnailKey, thumbnailUrl, mime, bytes, width, height, durationMs, waveform,
                fileName, altText, null, null, null, null, null, null, null);
    }

    public MediaRefResponse withState(String newState, String newViewOnceStatus) {
        return new MediaRefResponse(kind, storageKey, url, thumbnailKey, thumbnailUrl, mime, bytes, width, height,
                durationMs, waveform, fileName, altText, attachmentId, newState, viewOnce, newViewOnceStatus,
                variants, thumbhash, dominantColor);
    }

    /** BF3: attach the optimized variants (signed per member) and the paint-before-bytes placeholder. */
    public MediaRefResponse withOptimized(java.util.Map<String, String> newVariants, String newThumbhash, String newDominantColor,
                                          Integer newWidth, Integer newHeight) {
        return new MediaRefResponse(kind, storageKey, url, thumbnailKey, thumbnailUrl, mime, bytes,
                width != null ? width : newWidth, height != null ? height : newHeight, durationMs, waveform, fileName,
                altText, attachmentId, state, viewOnce, viewOnceStatus,
                newVariants == null || newVariants.isEmpty() ? null : java.util.Map.copyOf(newVariants), newThumbhash, newDominantColor);
    }

    /** The bytes are gone (deleted / blocked / expired): keep the card, drop every address. */
    public MediaRefResponse withoutAddresses(String newState) {
        return new MediaRefResponse(kind, null, null, null, null, mime, bytes, width, height,
                durationMs, waveform, fileName, altText, attachmentId, newState, viewOnce, viewOnceStatus,
                null, null, null);      // not even a blurred hint of a removed or blocked photo
    }
}
