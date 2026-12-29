package ak.dev.nibras.app.knowledge.topics;

import ak.dev.nibras.app.knowledge.entity.Topic;

/** A topic as it appears on a paper or question: enough to render a chip and link to it. */
public record TopicRef(Integer id, String slug, String nameEn, String nameAr, String nameCkb) {

    public static TopicRef of(Topic t) {
        return new TopicRef(t.getId(), t.getSlug(), t.getNameEn(), t.getNameAr(), t.getNameCkb());
    }
}
