package ak.dev.nibras.app.activity.controller;

import ak.dev.nibras.app.activity.dto.RecordReelViewRequest;
import ak.dev.nibras.app.activity.dto.ReelViewResponse;
import ak.dev.nibras.app.activity.service.ReelViewService;
import ak.dev.nibras.app.user.entity.User;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.UserMessages;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
public class ReelViewController {

    private final ReelViewService reelViewService;

    // Record a watched reel
    @PostMapping("/api/v1/posts/{postId}/reels/view")
    public ResponseEntity<ReelViewResponse> recordWatch(
            @PathVariable UUID postId,
            @Valid @RequestBody(required = false) RecordReelViewRequest req,
            @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(UserMessages.AUTHENTICATION_REQUIRED_MSG);
        Integer watchedSeconds = req != null ? req.getWatchedSeconds() : null;
        ReelViewResponse response = reelViewService.recordWatch(user.getId(), postId, watchedSeconds);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    // List my watched reels
    @GetMapping("/api/v1/users/me/reels/watched")
    public ResponseEntity<Page<ReelViewResponse>> listMyWatched(
            @PageableDefault(size = 20) Pageable pageable,
            @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(UserMessages.AUTHENTICATION_REQUIRED_MSG);
        return ResponseEntity.ok(reelViewService.listMyWatched(user.getId(), pageable));
    }

    /**
     * My watched reels by cursor, newest first. {@code since} / {@code until} are ISO-8601 instants (e.g.
     * 2026-12-29T00:00:00Z) bounding the watch time: since inclusive, until exclusive. {@code cursor} is the previous
     * page's {@code nextCursor}. Each row carries the reel's caption, still, video and author when the viewer may
     * still see the reel; otherwise {@code available} is false and only the id is sent.
     */
    @GetMapping("/api/v1/users/me/reels/watched/page")
    public ResponseEntity<ReelViewResponse.CursorPage> pageMyWatched(
            @RequestParam(required = false) String since,
            @RequestParam(required = false) String until,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit,
            @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(UserMessages.AUTHENTICATION_REQUIRED_MSG);
        return ResponseEntity.ok(reelViewService.pageMyWatched(
                user.getId(), instant("since", since), instant("until", until), cursor, limit));
    }

    private static java.time.Instant instant(String name, String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return java.time.Instant.parse(raw.strip());
        } catch (java.time.format.DateTimeParseException e) {
            throw new ak.dev.nibras.app.common.exception.AppException(name + " must be an ISO-8601 instant.",
                    HttpStatus.BAD_REQUEST, "INVALID_PARAM");
        }
    }

    // Delete one watch entry
    @DeleteMapping("/api/v1/users/me/reels/watched/{reelViewId}")
    public ResponseEntity<Void> deleteOne(
            @PathVariable UUID reelViewId,
            @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(UserMessages.AUTHENTICATION_REQUIRED_MSG);
        reelViewService.deleteOne(user.getId(), reelViewId);
        return ResponseEntity.noContent().build();
    }

    // Clear all watch history
    @DeleteMapping("/api/v1/users/me/reels/watched")
    public ResponseEntity<Map<String, Object>> deleteAll(@AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(UserMessages.AUTHENTICATION_REQUIRED_MSG);
        int deleted = reelViewService.deleteAll(user.getId());
        return ResponseEntity.ok(Map.of("deleted", deleted));
    }
}
