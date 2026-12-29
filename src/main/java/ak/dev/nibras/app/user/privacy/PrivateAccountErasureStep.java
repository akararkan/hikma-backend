package ak.dev.nibras.app.user.privacy;

import ak.dev.nibras.app.settings.data.erasure.AccountErasure;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Account erasure (docs/privacy/ACCOUNT_ERASURE.md): every follow request to or from the user and their privacy
 * settings row. Idempotent.
 */
@Component
public class PrivateAccountErasureStep implements AccountErasure.Step {

    private final AccountPrivacyService privacy;

    public PrivateAccountErasureStep(AccountPrivacyService privacy) { this.privacy = privacy; }

    @Override public String name() { return "privacy.follow-requests"; }
    @Override public AccountErasure.Phase phase() { return AccountErasure.Phase.ERASE; }

    @Override
    public void run(UUID userId) { privacy.eraseUser(userId); }
}
