package ak.dev.nibras.app.knowledge.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

@Table("madhhabs")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Madhhab {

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

    /** Soft-retire marker — see {@code Topic.archivedAt} for the rationale. */
    @Column("archived_at")
    private java.time.LocalDateTime archivedAt;
}
