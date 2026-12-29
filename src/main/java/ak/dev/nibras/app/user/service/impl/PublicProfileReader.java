package ak.dev.nibras.app.user.service.impl;

import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.user.dto.response.UserResponse;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.mapper.UserMapper;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * The cached, viewer-independent STRANGER view of a profile (no e-mail, role or verification state, no private-account
 * reduction). It is a separate bean so the {@code @Cacheable} proxy applies; {@link UserProfileServiceImpl} then adapts
 * the cached value to each viewer and never serves it to the account holder or an ADMIN (they get a fresh full view).
 *
 * <p>Nothing viewer-specific may ever be cached here: the cache is shared by every caller, anonymous included.</p>
 */
@Component
@RequiredArgsConstructor
public class PublicProfileReader {

    private final UserRepository userRepository;
    private final UserMapper     userMapper;

    @Transactional(readOnly = true)
    @Cacheable(value = "user-profile", key = "#userId")
    public UserResponse strangerView(UUID userId) {
        User user = userRepository.findActiveById(userId)
            .orElseThrow(() -> new ResourceNotFoundException("User", "id", userId));
        return userMapper.toPublicBase(user);
    }
}
