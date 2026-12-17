package ak.dev.nibras.app.admin.feed;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * The single runtime override row for the feed ranking knobs
 * (search-feed-trending.md §2.3 runtime tuning). PK is the fixed literal
 * {@code "default"} — one live config, versioned by audit trail, staged by
 * {@code rolloutPercent} (0 = nobody, 100 = everyone; users bucket by id
 * hash so a partial rollout is sticky per user, not random per request).
 *
 * <p>Nullable knob columns mean "inherit the compile-time default" — a PATCH
 * only pins what it names.</p>
 */
@Table("feed_ranking_config")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FeedRankingConfig {

    public static final String SINGLETON_ID = "default";

    @Id
    @Column("id")
    @Builder.Default
    private String id = SINGLETON_ID;

    @Column("enabled")
    @Builder.Default
    private boolean enabled = false;

    /** 0–100; users whose id-hash bucket is below this get the override. */
    @Column("rollout_percent")
    @Builder.Default
    private int rolloutPercent = 0;

    @Column("w_like")
     private Double wLike;
    @Column("w_comment")
  private Double wComment;
    @Column("w_share")
    private Double wShare;
    @Column("w_save")
     private Double wSave;
    @Column("w_view")
     private Double wView;
    @Column("w_affinity")
 private Double wAffinity;

    @Column("half_life_post")
     private Double halfLifePost;
    @Column("half_life_reel")
     private Double halfLifeReel;
    @Column("half_life_research")
 private Double halfLifeResearch;
    @Column("half_life_question")
 private Double halfLifeQuestion;

    @Column("boost_mutual")
 private Double boostMutual;
    @Column("boost_self")
   private Double boostSelf;
    @Column("damp_explore")
 private Double dampExplore;

    @Column("seen_damp")
     private Double seenDamp;
    @Column("explore_bonus")
 private Double exploreBonus;

    @Column("max_author_run")
 private Integer maxAuthorRun;

    @Column("updated_at")
    private LocalDateTime updatedAt;

    @Column("updated_by")
    private UUID updatedBy;
}
