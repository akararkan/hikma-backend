package ak.dev.nibras.app.signup;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

/** Fails closed: without a real provider nobody receives a code. In development use {@code app.signup.dev-echo-code=true}. */
@Slf4j
@Component
@ConditionalOnMissingBean(value = SignupCodeSender.class, ignored = NoProviderSignupCodeSender.class)
public class NoProviderSignupCodeSender implements SignupCodeSender {

    @Override
    public boolean send(String e164, String code) {
        log.debug("[SIGNUP] no code provider configured; nothing was sent");
        return false;
    }
}
