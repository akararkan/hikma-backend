package ak.dev.nibras.app.research.dto.request;

import ak.dev.nibras.app.research.enums.SourceType;
import jakarta.validation.constraints.Size;

public record UpdateSourceRequest(
        SourceType sourceType,
        @Size(max = 500) String title,
        @Size(max = 10000) String citationText,
        String url,
        @Size(max = 20) String isbn,
        Integer displayOrder
) {}
