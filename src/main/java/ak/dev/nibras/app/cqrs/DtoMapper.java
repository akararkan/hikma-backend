package ak.dev.nibras.app.cqrs;

import java.util.Collection;
import java.util.List;

/** Maps a domain object to its API contract (DTO). One small mapper bean per aggregate. */
public interface DtoMapper<S, T> {

    T toDto(S source);

    default List<T> toDtos(Collection<? extends S> sources) {
        return sources.stream().map(this::toDto).toList();
    }
}
