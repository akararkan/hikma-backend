package ak.dev.nibras.app.chat.dto.request;

import ak.dev.nibras.app.common.messages.ChatMessages;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * Inbound reference to an already-uploaded attachment. The bytes are uploaded
 * through the existing media API first; chat only carries the {@code storageKey}.
 */
@Data
public class MediaRefDto {

    /**
     * CH1: the id returned by {@code POST /api/v1/chat/uploads}. When present the server takes EVERYTHING else
     * about this attachment (key, mime, size, duration, waveform, thumbnail, file name) from its own record and
     * ignores the client's values; the attachment must be READY, yours, and not yet sent.
     */
    private java.util.UUID attachmentId;

    /** IMAGE | VIDEO | VOICE | FILE. */
    @Size(max = 16)
    private String kind;

    @Size(max = 512)
    private String storageKey;

    @Size(max = 512)
    private String url;

    @Size(max = 512)
    private String thumbnailKey;

    @Size(max = 512)
    private String thumbnailUrl;

    @Size(max = 128)
    private String mime;

    private Long bytes;
    private Integer width;
    private Integer height;
    private Integer durationMs;

    @Size(max = 20000)
    private String waveform;

    @Size(max = 300)
    private String fileName;

    @Size(max = 500)
    private String altText;
}
