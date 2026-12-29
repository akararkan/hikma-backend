package ak.dev.nibras.app.moderation.text.service;

/**
 * Runs the writes of one decision in a transaction of their own. A failed write of a decision must never poison the transaction of the request that
 * asked (the content write, the moderation case): the action of the decision is not changed by a failed save (BRIEF 5.10).
 */
@FunctionalInterface
public interface Atomic {
    void run(Runnable work);
}
