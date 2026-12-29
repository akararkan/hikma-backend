package ak.dev.nibras.app.notify;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * The ten settings groups of the notification screen (brief §5.1). A category owns several catalogue types and has
 * independent PUSH and INBOX switches. {@code SECURITY} is locked on: it cannot be turned off.
 */
public enum NotificationSettingsCategory {
    MESSAGES(true, true, false),
    COMMENTS(true, true, false),
    MENTIONS(true, true, false),
    LIKES(false, true, false),          // likes: inbox only by default (owner decision 6)
    FOLLOWERS(true, true, false),
    STORIES(true, true, false),
    SHARES(true, true, false),
    UPLOADS(true, true, false),
    /** Brief §5.1 says inbox OFF; kept ON because today's inbox already shows friend activity and announcements (owner decision 29). */
    SUGGESTIONS(false, true, false),
    SECURITY(true, true, true);

    private final boolean defaultPush;
    private final boolean defaultInbox;
    private final boolean locked;

    NotificationSettingsCategory(boolean defaultPush, boolean defaultInbox, boolean locked) {
        this.defaultPush = defaultPush;
        this.defaultInbox = defaultInbox;
        this.locked = locked;
    }

    public boolean defaultPush()  { return defaultPush; }
    public boolean defaultInbox() { return defaultInbox; }
    public boolean locked()       { return locked; }

    /** Catalogue types that belong to this category, in catalogue order. */
    public List<NotificationCatalogue> types() {
        return Arrays.stream(NotificationCatalogue.values()).filter(t -> t.category() == this).toList();
    }

    public static Optional<NotificationSettingsCategory> parse(String raw) {
        if (raw == null) return Optional.empty();
        try {
            return Optional.of(valueOf(raw.trim().toUpperCase()));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
