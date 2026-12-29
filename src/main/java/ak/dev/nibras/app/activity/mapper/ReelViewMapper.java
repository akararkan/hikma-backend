package ak.dev.nibras.app.activity.mapper;

import ak.dev.nibras.app.activity.cassandra.entity.ReelViewEntity;
import ak.dev.nibras.app.activity.dto.ReelViewResponse;
import ak.dev.nibras.app.common.util.TimeDisplayUtil;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

@Component
public class ReelViewMapper {

    public ReelViewResponse toResponse(ReelViewEntity r) {
        return toResponse(r, null);
    }

    /**
     * @param summary the reel as the viewer may see it now (caption, still, video, author), or null when it is gone
     *                or no longer visible to them: then only the id is sent and the client shows "unavailable".
     */
    public ReelViewResponse toResponse(ReelViewEntity r, ReelViewResponse.ReelSummary summary) {
        LocalDateTime ts = r.getCreatedAt() == null
                ? null
                : LocalDateTime.ofInstant(r.getCreatedAt(), ZoneOffset.UTC);
        return ReelViewResponse.builder()
                .id(r.getReelViewId())
                .watchedSeconds(r.getWatchedSeconds())
                .reel(summary != null ? summary : ReelViewResponse.ReelSummary.builder().id(r.getPostId()).build())
                .available(summary != null)
                .watchedAt(ts)
                .timeAgo(TimeDisplayUtil.timeAgo(ts))
                .formattedDate(TimeDisplayUtil.formattedDate(ts))
                .build();
    }
}
