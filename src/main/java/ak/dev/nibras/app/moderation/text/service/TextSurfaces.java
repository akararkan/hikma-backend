package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.text.rules.TextMod;

import java.util.regex.Pattern;

/** Which of the nine surfaces of text moderation a piece of text belongs to (docs/moderation/DESIGN.md section 1), and the server-side "targeted" rule. */
public final class TextSurfaces {

    private TextSurfaces() {
    }

    /** An @mention: an at sign that does not follow a letter or digit, then at least two name characters. */
    private static final Pattern MENTION = Pattern.compile("(?<![\\p{L}\\p{N}_])@[\\p{L}\\p{N}_.]{2,}");

    public static boolean hasMention(String text) {
        return text != null && MENTION.matcher(text).find();
    }

    /**
     * The surface of one field of a submission, or {@code null} when v2 does not read it (an image).
     *
     * @param reply the submission is a reply (a comment with a parent comment), set by the content service
     */
    public static String of(ModeratedEntityType type, String fieldName, boolean reply) {
        if (type == null) return null;
        if ("profile_bio".equals(fieldName)) return "bio";           // the rescan lane's read of a person's bio (carried by a neutral entity type)
        return switch (type) {
            case POST, STORY, STORY_POLL, CONTENT_ANNOTATION, RESEARCH -> "caption";
            case POST_COMMENT -> reply ? "reply" : "comment";
            case RESEARCH_COMMENT, QNA_ANSWER -> reply ? "reply" : "comment";
            case QNA_QUESTION -> fieldName != null && fieldName.startsWith("tag") ? "tag" : "comment";
            case CHAT_MESSAGE -> "chat";
            case CONVERSATION -> "display_name";
            case MEDIA_IMAGE -> null;
        };
    }

    public static boolean known(String surface) {
        return TextMod.SURFACES.contains(surface);
    }

    /** Surfaces the advisory check endpoint accepts (chat is checked inside the send request, search inside the search request). */
    public static boolean checkable(String surface) {
        return known(surface) && !surface.equals("chat") && !surface.equals("search");
    }
}
