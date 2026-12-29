package ak.dev.nibras.app.create.layout;

import ak.dev.nibras.app.post.dto.FocalPoint;
import ak.dev.nibras.app.post.dto.PostLayoutDto;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * The stored form of a post's layout ({@code posts_by_id.layout_json}) and its parse. Tolerant: unknown or malformed input
 * reads as "no layout" (the old behavior), never as an error on a read path.
 *
 * <pre>{"layout":{"mode":"CAROUSEL","frameMode":"FIRST","frameRatio":0.8,"version":1},
 *  "items":[{"fitMode":"FIT","focalX":0.5,"focalY":0.5,"altText":null}]}</pre>
 */
public final class PostLayout {

    private PostLayout() { }

    private static final ObjectMapper JSON = new ObjectMapper();

    public record ItemLayout(String fitMode, Double focalX, Double focalY, String altText) {
        public FocalPoint focal() { return focalX == null || focalY == null ? null : new FocalPoint(focalX, focalY); }
    }

    public record Stored(PostLayoutDto layout, List<ItemLayout> items) {
        /** The item layout at {@code i}, or null. */
        public ItemLayout item(int i) { return items == null || i < 0 || i >= items.size() ? null : items.get(i); }
    }

    public static String toJson(PostLayoutDto layout, List<ItemLayout> items) {
        ObjectNode root = JSON.createObjectNode();
        if (layout != null) {
            ObjectNode l = root.putObject("layout");
            l.put("mode", layout.mode());
            l.put("frameMode", layout.frameMode());
            if (layout.frameRatio() == null) l.putNull("frameRatio"); else l.put("frameRatio", layout.frameRatio());
            l.put("version", layout.version());
            if (layout.arrangement() != null) l.put("arrangement", layout.arrangement());
        }
        ArrayNode arr = root.putArray("items");
        if (items != null) {
            for (ItemLayout it : items) {
                ObjectNode n = arr.addObject();
                n.put("fitMode", it == null ? null : it.fitMode());
                if (it == null || it.focalX() == null) n.putNull("focalX"); else n.put("focalX", it.focalX());
                if (it == null || it.focalY() == null) n.putNull("focalY"); else n.put("focalY", it.focalY());
                n.put("altText", it == null ? null : it.altText());
            }
        }
        return root.toString();
    }

    /** @return null when there is nothing usable (a pre-create-flow post) */
    public static Stored parse(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode root = JSON.readTree(json);
            JsonNode l = root.get("layout");
            PostLayoutDto layout = l == null || l.isNull() ? null : new PostLayoutDto(
                    text(l, "mode"), text(l, "frameMode"),
                    l.hasNonNull("frameRatio") ? l.get("frameRatio").asDouble() : null,
                    l.hasNonNull("version") ? l.get("version").asInt() : 1,
                    text(l, "arrangement"));
            List<ItemLayout> items = new ArrayList<>();
            JsonNode arr = root.get("items");
            if (arr != null && arr.isArray()) {
                for (JsonNode n : arr) {
                    items.add(new ItemLayout(text(n, "fitMode"),
                            n.hasNonNull("focalX") ? n.get("focalX").asDouble() : null,
                            n.hasNonNull("focalY") ? n.get("focalY").asDouble() : null,
                            text(n, "altText")));
                }
            }
            return layout == null && items.isEmpty() ? null : new Stored(layout, items);
        } catch (Exception e) {
            return null;
        }
    }

    private static String text(JsonNode n, String f) { return n.hasNonNull(f) ? n.get(f).asText() : null; }
}
