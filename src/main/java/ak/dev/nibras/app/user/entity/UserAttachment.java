package ak.dev.nibras.app.user.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import lombok.*;

import java.util.UUID;

@Table("user_attachments")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserAttachment extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("profile_id")
    private UUID profileId;

    @Column("file_url")
    private String fileUrl;

    @Column("s3_key")
    private String s3Key;

    @Column("file_name")
    private String fileName;

    @Column("file_type")
    private String fileType;

    @Column("file_size")
    private Long fileSize;

    @Column("description")
    private String description;
}
