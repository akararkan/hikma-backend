package ak.dev.nibras.app.chat.links;

import com.fasterxml.jackson.annotation.JsonInclude;

/** What a link preview may contain (spec §5): the title, description and image — nothing else is read or kept. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LinkPreview(String url, String title, String description, String imageUrl, String siteName) {
    public boolean empty() { return title == null && description == null && imageUrl == null; }
}
