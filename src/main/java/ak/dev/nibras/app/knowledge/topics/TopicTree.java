package ak.dev.nibras.app.knowledge.topics;

import ak.dev.nibras.app.knowledge.entity.Topic;

import java.util.*;
import java.util.function.Predicate;

/**
 * The topic hierarchy held in memory. The taxonomy is a few dozen rows, so the
 * whole table is read once per request and walked here — simpler and faster
 * than recursive SQL for every question.
 */
public final class TopicTree {

    /** Root → topic → subtopic is plenty for a subject taxonomy and keeps pickers usable. */
    public static final int MAX_DEPTH = 3;

    private static final Comparator<Topic> ORDER = Comparator
            .comparingInt(Topic::getSortOrder)
            .thenComparing(t -> t.getNameEn() == null ? "" : t.getNameEn(), String.CASE_INSENSITIVE_ORDER);

    private final Map<Integer, Topic> byId = new LinkedHashMap<>();
    private final Map<Integer, List<Topic>> children = new HashMap<>();

    public TopicTree(Iterable<Topic> all) {
        for (Topic t : all) byId.put(t.getId(), t);
        for (Topic t : byId.values()) {
            children.computeIfAbsent(t.getParentId(), k -> new ArrayList<>()).add(t);
        }
        children.values().forEach(list -> list.sort(ORDER));
    }

    public Optional<Topic> get(Integer id) {
        return Optional.ofNullable(id == null ? null : byId.get(id));
    }

    /** By numeric id or by slug. */
    public Optional<Topic> find(String ref) {
        if (ref == null || ref.isBlank()) return Optional.empty();
        String r = ref.trim();
        if (r.chars().allMatch(Character::isDigit) && r.length() < 10) {
            return get(Integer.parseInt(r));
        }
        return byId.values().stream().filter(t -> r.equalsIgnoreCase(t.getSlug())).findFirst();
    }

    public List<Topic> childrenOf(Integer parentId, Predicate<Topic> keep) {
        return children.getOrDefault(parentId, List.of()).stream().filter(keep).toList();
    }

    /** From the root down to (and including) the topic. */
    public List<Topic> path(Topic topic) {
        LinkedList<Topic> out = new LinkedList<>();
        Set<Integer> seen = new HashSet<>();
        for (Topic t = topic; t != null && seen.add(t.getId()); t = byId.get(t.getParentId())) {
            out.addFirst(t);
        }
        return out;
    }

    /** The topic and every topic below it. */
    public Set<Integer> withDescendants(Integer id, Predicate<Topic> keep) {
        Set<Integer> out = new LinkedHashSet<>();
        Deque<Integer> todo = new ArrayDeque<>(List.of(id));
        while (!todo.isEmpty()) {
            Integer next = todo.pop();
            Topic t = byId.get(next);
            if (t == null || !keep.test(t) || !out.add(next)) continue;
            for (Topic c : children.getOrDefault(next, List.of())) todo.push(c.getId());
        }
        return out;
    }

    /** Depth of a topic: 1 for a root. */
    public int depth(Topic topic) {
        return path(topic).size();
    }

    /** Height of the subtree under a topic: 1 for a leaf. */
    public int height(Integer id) {
        int best = 0;
        for (Topic c : children.getOrDefault(id, List.of())) best = Math.max(best, height(c.getId()));
        return best + 1;
    }

    /**
     * Why moving {@code topicId} under {@code newParentId} is not allowed, or
     * {@code null} if it is: a topic cannot sit under itself or under one of its
     * own descendants, and the tree may not grow deeper than {@link #MAX_DEPTH}.
     */
    public String placementProblem(Integer topicId, Integer newParentId) {
        if (newParentId == null) {
            return height(topicId) > MAX_DEPTH ? "The tree would be deeper than " + MAX_DEPTH + " levels." : null;
        }
        Topic parent = byId.get(newParentId);
        if (parent == null) return "Parent topic " + newParentId + " does not exist.";
        if (Objects.equals(topicId, newParentId)) return "A topic cannot be its own parent.";
        if (topicId != null && withDescendants(topicId, t -> true).contains(newParentId)) {
            return "A topic cannot be placed under one of its own subtopics.";
        }
        int depth = depth(parent) + (topicId == null ? 1 : height(topicId));
        return depth > MAX_DEPTH ? "The tree would be deeper than " + MAX_DEPTH + " levels." : null;
    }

    public Collection<Topic> all() {
        return byId.values();
    }
}
