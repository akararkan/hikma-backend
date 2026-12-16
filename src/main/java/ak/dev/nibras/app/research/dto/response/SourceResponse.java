package ak.dev.nibras.app.research.dto.response;

import ak.dev.nibras.app.research.enums.SourceType;

import java.util.UUID;

public record SourceResponse(
    UUID id,
    SourceType sourceType,
    String title,
    String citationText,
    String url,
    String isbn,
    String fileUrl,
    String originalFileName,
    String mimeType,
    Long fileSize,
    Integer displayOrder
) {}
