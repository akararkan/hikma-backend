package ak.dev.nibras.app.moderation.text.job;

import ak.dev.nibras.app.moderation.service.ModerationSubmission;

import java.util.Optional;

/**
 * How the rescan lane reads the CURRENT text of an item (the decision rows keep no text). One bean per kind of item, added by each content
 * service as it joins text moderation v2. Returns empty when the item is gone or cannot be read.
 */
public interface RescanSource {

    /** {@code entityType} is a {@code ModeratedEntityType} name. */
    boolean supports(String entityType);

    /** The fields of the item as a submission ({@code reply} says whether it is a reply), or empty. */
    Optional<Item> load(String entityType, String entityRef);

    record Item(ModerationSubmission submission, boolean reply) {
    }
}
