package ak.dev.nibras.app.user.entity;

import org.springframework.data.relational.core.mapping.Column;
import lombok.*;

import java.io.Serializable;
import java.util.UUID;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode
public class UserRestrictionId implements Serializable {

    @Column("restrictor_id")
    private UUID restrictorId;

    @Column("restricted_id")
    private UUID restrictedId;
}
