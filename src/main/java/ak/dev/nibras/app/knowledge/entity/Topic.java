package ak.dev.nibras.app.knowledge.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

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

    @Column("name_en")
    private String nameEn;

    @Column("name_ar")
    private String nameAr;

    @Column("name_ckb")
    private String nameCkb;

    /**
     * Soft-retire marker (knowledge-vocabulary.md §5): a retired row leaves
     * the pickers but stays resolvable by id, so existing profile references
     * never orphan. Hard delete is deliberately not offered.
     */
    @Column("archived_at")
    private java.time.LocalDateTime archivedAt;
}
