package ak.dev.nibras.app.knowledge.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;

import java.text.Normalizer;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.UUID;

/**
 * A subject in the knowledge taxonomy — "Fiqh", "Hadith", "Islamic Finance".
 *
 * <p>Topics form a tree ({@link #parentId}), carry their name and description
 * in English, Arabic and Kurdish, and go through approval: anyone with a
 * scholarly role may propose one ({@link TopicStatus#PENDING}); it becomes
 * usable when an admin approves it. {@link TopicVisibility#HIDDEN} keeps an
 * approved topic out of public lists without breaking the content filed under
 * it.</p>
 *
 * <p>The id stays an integer: it is a small, curated vocabulary, the id is
 * part of the public API ({@code topicId} in profiles), and every row is
 * reached by id or slug, never guessed.</p>
 */
@Table("topics")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Topic {

    @Id
    @AutoId
    @Column("id")
    private Integer id;

    /** URL name, unique: {@code /topics/usul-al-fiqh}. */
    @Column("slug")
    private String slug;

    @Column("parent_id")
    private Integer parentId;

    @Column("name_en")
    private String nameEn;

    @Column("name_ar")
    private String nameAr;

    @Column("name_ckb")
    private String nameCkb;

    @Column("description_en")
    private String descriptionEn;

    @Column("description_ar")
    private String descriptionAr;

    @Column("description_ckb")
    private String descriptionCkb;

    @Column("visibility")
    @Builder.Default
    private TopicVisibility visibility = TopicVisibility.PUBLIC;

    @Column("status")
    @Builder.Default
    private TopicStatus status = TopicStatus.APPROVED;

    /** Position among siblings; lower first, then by English name. */
    @Column("sort_order")
    @Builder.Default
    private int sortOrder = 0;

    /** Maintained by atomic UPDATEs in {@code TopicFollowRepository}; never written from here. */
    @Column("follower_count")
    @InsertOnlyProperty
    @Builder.Default
    private long followerCount = 0L;

    @JsonIgnore
    @Column("proposed_by")
    private UUID proposedBy;

    @JsonIgnore
    @Column("reviewed_by")
    private UUID reviewedBy;

    @JsonIgnore
    @Column("reviewed_at")
    private LocalDateTime reviewedAt;

    @JsonIgnore
    @Column("review_note")
    private String reviewNote;

    /**
     * Soft-retire marker (knowledge-vocabulary.md §5): a retired row leaves
     * the pickers but stays resolvable by id, so existing profile references
     * never orphan. Hard delete is deliberately not offered.
     */
    @Column("archived_at")
    private LocalDateTime archivedAt;

    @JsonIgnore
    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @JsonIgnore
    @Column("updated_at")
    private LocalDateTime updatedAt;

    /** Approved, public and not retired: what members may pick and browse. */
    @JsonIgnore
    public boolean isUsable() {
        return status == TopicStatus.APPROVED && visibility == TopicVisibility.PUBLIC && archivedAt == null;
    }

    @BeforeInsert
    void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) createdAt = now;
        updatedAt = now;
        if (slug == null || slug.isBlank()) slug = slugOf(nameEn);
    }

    @BeforeUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    /** "Usul al-Fiqh" → "usul-al-fiqh"; accents dropped; never empty. */
    public static String slugOf(String name) {
        String base = name == null ? "" : Normalizer.normalize(name, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("(^-+|-+$)", "");
        if (base.length() > 100) base = base.substring(0, 100).replaceAll("-+$", "");
        return base.isEmpty() ? "topic" : base;
    }
}
