package ak.dev.nibras.app.moderation.text.service;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One connection, never two. The write that asks for a decision ({@code ContentModerationService.submit}) already runs in a transaction of its own; a
 * second REQUIRES_NEW here held a second connection from the pool while the first waited, so a burst of writes could take every connection and wait for
 * more (a deadlock of the pool, 30 s per request). NESTED runs the decision's writes in a SAVEPOINT of the caller's transaction: a failed save rolls back
 * to the savepoint only (the caller's transaction is not poisoned, BRIEF 5.10), and with no transaction around it simply starts one.
 */
@Component
public class SpringAtomic implements Atomic {

    private final TransactionTemplate template;

    public SpringAtomic(PlatformTransactionManager tm) {
        this.template = new TransactionTemplate(tm);
        this.template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    @Override
    public void run(Runnable work) {
        template.executeWithoutResult(s -> work.run());
    }
}
