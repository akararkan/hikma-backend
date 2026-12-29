package ak.dev.nibras.app.user.service.impl;

import ak.dev.nibras.app.signup.PhoneLoginResolver;
import ak.dev.nibras.app.user.dto.request.AuthRequests;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Sign-in: NFKC fallback for passwords hashed by sign-up, and no account-state leak through a phone number. Synthetic data only. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AuthServicePasswordLoginTest {

    @Mock AuthenticationManager authenticationManager;
    @Mock UserRepository userRepository;
    @Mock PhoneLoginResolver phoneLoginResolver;
    @Mock ak.dev.nibras.app.security.login.service.LoginEventService loginEventService;
    PasswordEncoder encoder = new BCryptPasswordEncoder(4);
    @InjectMocks AuthServiceImpl service;

    // "ﬁ" (U+FB01, a ligature) becomes "fi" under NFKC; so this password changes when normalised.
    static final String TYPED = "pass\uFB01x-Secret-1";
    static final String NORMALISED = java.text.Normalizer.normalize(TYPED, java.text.Normalizer.Form.NFKC);

    @BeforeEach
    void wire() throws Exception {
        var f = AuthServiceImpl.class.getDeclaredField("passwordEncoder");
        f.setAccessible(true);
        f.set(service, encoder);
    }

    private User account(String hash, boolean suspended) {
        User u = new User();
        u.setUsername("nibras_test");
        u.setPassword(hash);
        return u;
    }

    @Test
    void passwordHashedFromTheNormalisedFormStillSignsIn() {
        Authentication ok = new UsernamePasswordAuthenticationToken("nibras_test", "x");
        when(authenticationManager.authenticate(any())).thenAnswer(i -> {
            UsernamePasswordAuthenticationToken t = i.getArgument(0);
            if (NORMALISED.equals(t.getCredentials())) return ok;
            throw new BadCredentialsException("Bad credentials");
        });
        assertNotEquals(TYPED, NORMALISED);
        assertSame(ok, service.authenticateWithFallback("nibras_test", TYPED));
        verify(authenticationManager, times(2)).authenticate(any());
    }

    @Test
    void passwordAsTypedIsTriedFirstAndNoSecondTryWhenItWorks() {
        Authentication ok = new UsernamePasswordAuthenticationToken("nibras_test", "x");
        when(authenticationManager.authenticate(any())).thenReturn(ok);
        assertSame(ok, service.authenticateWithFallback("nibras_test", TYPED));
        verify(authenticationManager, times(1)).authenticate(any());
    }

    @Test
    void aPlainWrongPasswordIsTriedOnceWhenNormalisingChangesNothing() {
        when(authenticationManager.authenticate(any())).thenThrow(new BadCredentialsException("Bad credentials"));
        assertThrows(BadCredentialsException.class, () -> service.authenticateWithFallback("nibras_test", "plain-ascii-1"));
        verify(authenticationManager, times(1)).authenticate(any());
    }

    @Test
    void aLockedAccountIsNotRetried() {
        when(authenticationManager.authenticate(any())).thenThrow(new LockedException("locked"));
        assertThrows(LockedException.class, () -> service.authenticateWithFallback("nibras_test", TYPED));
        verify(authenticationManager, times(1)).authenticate(any());
    }

    @Test
    void phoneSignInWithAWrongPasswordLooksLikeAnUnknownUserEvenForALockedAccount() {
        when(phoneLoginResolver.resolve("+9647700000001")).thenReturn("nibras_test");
        when(userRepository.findByUsernameAndDeletedAtIsNull("nibras_test")).thenReturn(Optional.of(account(encoder.encode("right-Password-9"), true)));
        when(authenticationManager.authenticate(any())).thenThrow(new LockedException("locked"));

        assertThrows(BadCredentialsException.class,
                () -> service.login(new AuthRequests.LoginRequest("+9647700000001", "wrong-Password-9"), null));
        verify(authenticationManager, never()).authenticate(any());
    }

    @Test
    void phoneSignInWithTheRightPasswordReachesTheNormalChecks() {
        when(phoneLoginResolver.resolve("+9647700000001")).thenReturn("nibras_test");
        when(userRepository.findByUsernameAndDeletedAtIsNull("nibras_test")).thenReturn(Optional.of(account(encoder.encode("right-Password-9"), false)));
        when(authenticationManager.authenticate(any())).thenThrow(new LockedException("locked"));

        assertThrows(LockedException.class,
                () -> service.login(new AuthRequests.LoginRequest("+9647700000001", "right-Password-9"), null));
        verify(authenticationManager, atLeastOnce()).authenticate(any());
    }

    @Test
    void phoneSignInAcceptsAPasswordThatWasHashedNormalised() {
        when(phoneLoginResolver.resolve("+9647700000001")).thenReturn("nibras_test");
        when(userRepository.findByUsernameAndDeletedAtIsNull("nibras_test")).thenReturn(Optional.of(account(encoder.encode(NORMALISED), false)));
        assertTrue(service.passwordMatchesAccount("nibras_test", TYPED));
        assertFalse(service.passwordMatchesAccount("nibras_test", "other-Password-1"));
    }

    @Test
    void unknownAccountNeverMatches() {
        when(userRepository.findByUsernameAndDeletedAtIsNull("ghost")).thenReturn(Optional.empty());
        assertFalse(service.passwordMatchesAccount("ghost", "anything-1234"));
    }
}
