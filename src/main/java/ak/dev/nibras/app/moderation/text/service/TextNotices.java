package ak.dev.nibras.app.moderation.text.service;

import java.util.UUID;

/** The generic notices of text moderation ({@code mod.*} keys, English text, never the text of anybody). Never throws. */
public interface TextNotices {
    void appealAnswered(UUID userId, boolean overturned);

    void reviewOverturned(UUID userId);
}
