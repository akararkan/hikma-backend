package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService.EditPostCommand;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The strict, per-type reading of {@code PATCH /api/v1/posts/{id}} (docs/post-actions/DESIGN.md, decision Y7).
 *
 * <p>The body is read as raw JSON so that nothing is silently ignored any more: a field the post's type does not allow, a field
 * that is locked (the media list, the audio, the type), or one that does not exist, answers {@code 400 FIELD_NOT_EDITABLE} with
 * {@code details.fields = [names]} (names only, never values) and NOTHING is changed. Two tolerances keep old apps working:
 * {@code userId} and {@code authorId} in the body are ignored (the owner comes from the session), and a locked media or audio field
 * sent back UNCHANGED (an old client echoing the whole post) is accepted as a no-op.</p>
 *
 * <table>
 *   <caption>What each type may change</caption>
 *   <tr><th>Type</th><th>Fields</th></tr>
 *   <tr><td>TEXT, VOICE_POST, REPOST</td><td>caption/text, visibility, commentsOff, topic</td></tr>
 *   <tr><td>EMBEDDED (photo(s) / video)</td><td>the above + location, layout (incl. alt texts), removeMediaId (one photo, never the last), coverUrl (a video's cover)</td></tr>
 *   <tr><td>REEL</td><td>caption/text, coverUrl, visibility, commentsOff, topic</td></tr>
 * </table>
 * {@code tags} and {@code mentions} are NOT editable fields: they are derived from the caption (a #tag or @name written in it), so
 * they change only when the caption does. A body that carries either one is refused with 400 {@code FIELD_NOT_EDITABLE} (review M5),
 * because a client-side list that disagrees with the caption would otherwise be silently dropped.
 */
public final class PostEditPolicy {

    private PostEditPolicy() { }

    enum Concept { TEXT, TAGS, MENTIONS, LOCATION, VISIBILITY, COMMENTS_OFF, LAYOUT, REMOVE_MEDIA, COVER, TOPIC }

    private static final Map<String, Concept> KEYS = new LinkedHashMap<>();
    static {
        for (String k : new String[]{"textContent", "text", "content", "body", "caption"}) KEYS.put(k, Concept.TEXT);
        KEYS.put("tags", Concept.TAGS);
        KEYS.put("mentions", Concept.MENTIONS);
        for (String k : new String[]{"location", "locationName", "locationLat", "locationLng"}) KEYS.put(k, Concept.LOCATION);
        KEYS.put("visibility", Concept.VISIBILITY);
        KEYS.put("audience", Concept.VISIBILITY);
        KEYS.put("commentsOff", Concept.COMMENTS_OFF);
        KEYS.put("layout", Concept.LAYOUT);
        KEYS.put("removeMediaId", Concept.REMOVE_MEDIA);
        KEYS.put("coverUrl", Concept.COVER);
        KEYS.put("topicId", Concept.TOPIC);
        KEYS.put("clearTopic", Concept.TOPIC);
    }
    /** Identity keys of a body: ignored, the server knows who is asking and which post. */
    private static final Set<String> IGNORED = Set.of("userId", "authorId", "id");
    /** Locked media / audio fields a client may echo back unchanged. */
    private static final Set<String> ECHO = Set.of("mediaUrls", "mediaTypes", "media", "images", "audioTrackUrl", "audioTrackName", "thumbnailUrl");

    static Set<Concept> allowed(String postType, boolean hasVideo) {
        String t = postType == null ? "TEXT" : postType.toUpperCase(java.util.Locale.ROOT);
        EnumSet<Concept> base = EnumSet.of(Concept.TEXT, Concept.VISIBILITY, Concept.COMMENTS_OFF, Concept.TOPIC);
        switch (t) {
            case "EMBEDDED" -> {
                base.add(Concept.LOCATION); base.add(Concept.LAYOUT); base.add(Concept.REMOVE_MEDIA);
                if (hasVideo) base.add(Concept.COVER);
            }
            case "REEL" -> base.add(Concept.COVER);
            default -> { }
        }
        return base;
    }

    /** The reading of one body. */
    public record Parsed(EditPostCommand command, Boolean commentsOff, JsonNode layout, List<String> touched) {
        /** True when the body asks for nothing that is not already so. */
        public boolean isEmpty() {
            return command.textContent() == null && command.visibility() == null && command.locationName() == null && command.locationLat() == null
                    && command.locationLng() == null && !Boolean.TRUE.equals(command.clearLocation()) && command.topicId() == null
                    && !Boolean.TRUE.equals(command.clearTopic()) && command.removeMediaId() == null && command.coverUrl() == null
                    && commentsOff == null && layout == null;
        }
    }

    public static Parsed parse(PostByIdEntity post, JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new BadRequestException("Send the fields to change as a JSON object.", "INVALID_BODY");
        }
        boolean hasVideo = post.getMediaTypes() != null && post.getMediaTypes().stream().anyMatch(t -> "VIDEO".equalsIgnoreCase(t));
        Set<Concept> allowed = allowed(post.getPostType(), hasVideo);
        List<String> notEditable = new ArrayList<>();

        String text = null, visibility = null, locationName = null, removeMediaId = null, coverUrl = null;
        Double lat = null, lng = null;
        boolean clearLocation = false, clearTopic = false;
        Integer topicId = null;
        Boolean commentsOff = null;
        JsonNode layout = null;
        List<String> touched = new ArrayList<>();

        Iterator<Map.Entry<String, JsonNode>> it = body.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            String key = e.getKey();
            JsonNode v = e.getValue();
            if (IGNORED.contains(key)) continue;
            if (ECHO.contains(key)) {
                if (!sameAsStored(post, key, v)) notEditable.add(key);
                continue;
            }
            Concept c = KEYS.get(key);
            if (c == null || !allowed.contains(c)) { notEditable.add(key); continue; }
            switch (c) {
                case TEXT -> {
                    if (v.isNull()) break;
                    if (!v.isTextual()) throw invalid(key);
                    if (text == null) text = v.asText();
                    touched.add("text");
                }
                case TAGS, MENTIONS -> {
                    if (v.isNull()) break;
                    if (!v.isArray() || v.size() > 50) throw invalid(key);
                    for (JsonNode n : v) if (!n.isTextual() || n.asText().length() > 200) throw invalid(key);
                }
                case LOCATION -> {
                    switch (key) {
                        case "location" -> {
                            if (v.isNull()) { clearLocation = true; }
                            else if (v.isObject()) {
                                JsonNode n = v.has("name") ? v.get("name") : v.get("locationName");
                                if (n != null && !n.isNull()) { if (!n.isTextual()) throw invalid(key); locationName = n.asText(); }
                                JsonNode la = v.has("lat") ? v.get("lat") : v.get("latitude");
                                JsonNode lo = v.has("lng") ? v.get("lng") : v.get("longitude");
                                if (la != null && !la.isNull()) { if (!la.isNumber()) throw invalid(key); lat = la.asDouble(); }
                                if (lo != null && !lo.isNull()) { if (!lo.isNumber()) throw invalid(key); lng = lo.asDouble(); }
                                if (locationName == null && lat == null && lng == null) clearLocation = true;
                            } else throw invalid(key);
                        }
                        case "locationName" -> {
                            if (v.isNull()) clearLocation = true;
                            else if (v.isTextual()) locationName = v.asText();
                            else throw invalid(key);
                        }
                        default -> {
                            if (v.isNull()) break;
                            if (!v.isNumber()) throw invalid(key);
                            if (key.equals("locationLat")) lat = v.asDouble(); else lng = v.asDouble();
                        }
                    }
                    touched.add("location");
                }
                case VISIBILITY -> {
                    if (v.isNull()) break;
                    if (!v.isTextual()) throw invalid(key);
                    visibility = v.asText();
                    touched.add("visibility");
                }
                case COMMENTS_OFF -> {
                    if (v.isNull()) break;
                    if (!v.isBoolean()) throw invalid(key);
                    commentsOff = v.asBoolean();
                    touched.add("commentsOff");
                }
                case LAYOUT -> {
                    if (v.isNull()) break;
                    if (!v.isObject()) throw invalid(key);
                    layout = v;
                    touched.add("layout");
                }
                case REMOVE_MEDIA -> {
                    if (v.isNull()) break;
                    if (!v.isTextual() || v.asText().isBlank()) throw invalid(key);
                    removeMediaId = v.asText();
                    touched.add("media");
                }
                case COVER -> {
                    if (v.isNull()) break;
                    if (!v.isTextual() || v.asText().isBlank()) throw invalid(key);
                    coverUrl = v.asText();
                    touched.add("cover");
                }
                case TOPIC -> {
                    if (v.isNull()) break;
                    if (key.equals("clearTopic")) {
                        if (!v.isBoolean()) throw invalid(key);
                        clearTopic = v.asBoolean();
                    } else {
                        if (!v.isInt()) throw invalid(key);
                        topicId = v.asInt();
                    }
                    touched.add("topic");
                }
                default -> notEditable.add(key);
            }
        }
        if (lat != null && (lat.isNaN() || lat < -90 || lat > 90)) throw invalid("locationLat");
        if (lng != null && (lng.isNaN() || lng < -180 || lng > 180)) throw invalid("locationLng");
        if (!notEditable.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (String n : notEditable) {
                String safe = n.length() <= 40 && n.matches("[A-Za-z0-9_.\\-]+") ? n : "?";
                if (!names.contains(safe) && names.size() < 20) names.add(safe);
            }
            throw new BadRequestException("These fields cannot be edited on this post.", "FIELD_NOT_EDITABLE", Map.of("fields", names));
        }
        EditPostCommand cmd = new EditPostCommand(text, visibility, locationName, lat, lng, clearLocation ? Boolean.TRUE : null,
                topicId, clearTopic ? Boolean.TRUE : null, removeMediaId, coverUrl, null);
        return new Parsed(cmd, commentsOff, layout, touched);
    }

    private static BadRequestException invalid(String key) {
        String safe = key.length() <= 40 && key.matches("[A-Za-z0-9_.\\-]+") ? key : "?";
        return new BadRequestException("This field has the wrong shape.", "INVALID_FIELD", Map.of("fields", List.of(safe)));
    }

    /** A locked field echoed back as it is: accepted (an old client sends the whole post back). */
    private static boolean sameAsStored(PostByIdEntity post, String key, JsonNode v) {
        if (v == null || v.isNull()) return true;
        switch (key) {
            case "mediaUrls", "media", "images" -> { return sameList(post.getMediaUrls(), v); }
            case "mediaTypes" -> { return sameList(post.getMediaTypes(), v); }
            case "audioTrackUrl" -> { return v.isTextual() && v.asText().equals(post.getAudioTrackUrl()); }
            case "audioTrackName" -> { return v.isTextual() && v.asText().equals(post.getAudioTrackName()); }
            case "thumbnailUrl" -> { return v.isTextual() && v.asText().equals(post.getThumbnailUrl()); }
            default -> { return false; }
        }
    }

    private static boolean sameList(List<String> stored, JsonNode v) {
        if (!v.isArray()) return false;
        List<String> have = stored == null ? List.of() : stored;
        if (have.size() != v.size()) return false;
        for (int i = 0; i < have.size(); i++) if (!v.get(i).isTextual() || !v.get(i).asText().equals(have.get(i))) return false;
        return true;
    }
}
