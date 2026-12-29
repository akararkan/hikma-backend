package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.text.rules.TextMod;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * The private model service as the pipeline sees it. Every method fails OPEN: a missing answer is {@code null} or empty, never an exception, and
 * a failed model call never blocks, holds or strikes anybody (BRIEF 5.10). Implemented by {@link TextModelClient}; tests use a fake.
 */
public interface TextModel {

    /** True when the service says it is ready (cached a few seconds). Not ready is treated as down. */
    boolean ready();

    /**
     * One score per piece (a {@code null} element = that piece failed), or {@code null} when the whole call failed, timed out, was refused or the
     * service is not ready.
     */
    List<Double> classify(List<String> pieces, Duration budget);

    /** The second opinion for the whole text, asked once, no retry; empty when it failed, timed out or the guard is off. */
    Optional<TextMod.Guard> guard(String text, Duration budget);

    /** Model and revision of the last answer, for the decision rows ({@code none} before any answer). At most 80 characters. */
    String modelVersion();
}
