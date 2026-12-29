package ak.dev.nibras.app.suggestions.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The wire shapes of /api/v1/suggestions and /api/v1/me/suggestion-settings. All new, so nothing existing changes. */
public final class SuggestionDtos {

    private SuggestionDtos() {}

    /** One reason per card, as a key the app turns into words; {@code count} only for {@code mutual}. */
    public record Reason(String key, Integer count) {}

    /**
     * One suggested account. {@code hasActiveStory} is true only for an active story this viewer may watch, and never
     * for a private account. {@code followStatus}: NONE, FOLLOWING or REQUESTED.
     */
    public record Account(UUID id, String username, String displayName, String avatarUrl, boolean verified,
                          boolean isPrivate, Reason reason, boolean famous, boolean hasActiveStory, Instant storyAt,
                          String followStatus) {}

    public record Page(List<Account> items, String nextCursor) {}

    public record DismissRequest(Boolean forever) {}

    public record Settings(boolean suggestMe, boolean followBack, boolean friendJoined, boolean weeklySuggestions,
                           boolean popularPick, int quietStartHour, int quietEndHour, String timeZone) {}

    /** Every field optional: only what is sent changes. */
    public record SettingsPatch(Boolean suggestMe, Boolean followBack, Boolean friendJoined, Boolean weeklySuggestions,
                                Boolean popularPick, Integer quietStartHour, Integer quietEndHour, String timeZone) {}
}
