package ak.dev.nibras.app.user.service.impl;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.DuplicateResourceException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.UserMessages;
import ak.dev.nibras.app.security.SecurityUtils;
import ak.dev.nibras.app.user.dto.response.UserResponse;
import ak.dev.nibras.app.user.entity.CloseFriendsList;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.mapper.UserMapper;
import ak.dev.nibras.app.user.repository.CloseFriendsRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.CloseFriendsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class CloseFriendsServiceImpl implements CloseFriendsService {

    private final CloseFriendsRepository closeFriendsRepository;
    private final UserRepository         userRepository;
    private final UserMapper             userMapper;

    @Override
    @Transactional(readOnly = true)
    public Page<UserResponse> getMyCloseFriends(Pageable pageable) {
        UUID myId = authenticatedUserId();
        Page<CloseFriendsList> page = closeFriendsRepository.findByOwnerId(myId, pageable);
        java.util.Map<UUID, UserResponse> friends = userMapper.toResponses(userRepository.findAllById(
                page.getContent().stream().map(cf -> cf.getId().getFriendId()).toList()));
        return page.map(cf -> friends.get(cf.getId().getFriendId()));
    }

    @Override
    public void addCloseFriend(UUID friendId) {
        UUID myId = authenticatedUserId();
        if (myId.equals(friendId))
            throw new BadRequestException(UserMessages.SELF_ACTION_MSG, UserMessages.SELF_ACTION);
        if (closeFriendsRepository.existsByIdOwnerIdAndIdFriendId(myId, friendId))
            throw new DuplicateResourceException(UserMessages.CLOSE_FRIEND_DUPLICATE_MSG);

        User me     = findActiveOrThrow(myId);
        User friend = findActiveOrThrow(friendId);

        CloseFriendsList.CloseFriendsId id = new CloseFriendsList.CloseFriendsId(myId, friendId);
        CloseFriendsList cf = CloseFriendsList.builder()
            .id(id).build();
        closeFriendsRepository.insert(cf);
        log.info("User [{}] added [{}] to close friends", myId, friendId);
    }

    @Override
    public void removeCloseFriend(UUID friendId) {
        UUID myId = authenticatedUserId();
        CloseFriendsList.CloseFriendsId id = new CloseFriendsList.CloseFriendsId(myId, friendId);
        if (!closeFriendsRepository.existsById(id))
            throw new ResourceNotFoundException(UserMessages.CLOSE_FRIEND_NOT_FOUND_MSG);
        closeFriendsRepository.deleteById(id);
        log.info("User [{}] removed [{}] from close friends", myId, friendId);
    }

    private User findActiveOrThrow(UUID id) {
        return userRepository.findActiveById(id)
            .orElseThrow(() -> new ResourceNotFoundException("User", "id", id));
    }

    private UUID authenticatedUserId() {
        return SecurityUtils.getCurrentUserId()
            .orElseThrow(() -> new UnauthorizedException(UserMessages.MUST_BE_AUTHENTICATED_BRIEF_MSG));
    }
}
