package ak.dev.nibras.app.media.video;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;
import java.util.Set;

/** Turns {@code ffprobe -of json -show_format -show_streams} into a {@link ProbeInfo}. Pure and tolerant of missing fields. */
public final class FfprobeParser {

    private FfprobeParser() { }

    /** Demuxers a phone / editor actually produces. Anything else (concat, hls, image2, rtsp, sdp…) is refused (spec §13). */
    public static final Set<String> ACCEPTED_FORMAT_TOKENS = Set.of(
            "mov", "mp4", "m4a", "3gp", "3g2", "mj2", "matroska", "webm", "avi", "mpegts", "flv", "mpeg", "asf", "ogg");

    public static ProbeInfo parse(JsonNode root, long fileBytes) {
        JsonNode fmt = root.path("format");
        String formatName = fmt.path("format_name").asText("");
        double duration = num(fmt.path("duration"), 0);
        long containerBr = (long) num(fmt.path("bit_rate"), 0);

        JsonNode v = null, a = null;
        int videos = 0, audios = 0;
        boolean attachedOnly = true;
        for (JsonNode s : root.path("streams")) {
            String type = s.path("codec_type").asText("");
            if (type.equals("video")) {
                boolean attached = s.path("disposition").path("attached_pic").asInt(0) == 1;
                videos++;
                if (!attached) attachedOnly = false;
                if (v == null && !attached) v = s;
            } else if (type.equals("audio")) {
                audios++;
                if (a == null) a = s;
            }
        }
        int total = root.path("streams").size();
        if (v == null) {
            return new ProbeInfo(formatName, fileBytes, duration, containerBr, false, "", "", "", 8, 0, 0, 0, 0, false, 0, 0,
                    "", "", "", false, a != null, a == null ? "" : a.path("codec_name").asText(""), a == null ? "" : a.path("profile").asText(""),
                    a == null ? 0 : a.path("channels").asInt(0), a == null ? 0 : (int) num(a.path("sample_rate"), 0), a == null ? 0 : (long) num(a.path("bit_rate"), 0),
                    videos, audios, total, attachedOnly, 1, 1);
        }

        double fps = rate(v.path("r_frame_rate").asText(""));
        double avg = rate(v.path("avg_frame_rate").asText(""));
        if (fps <= 0) fps = avg;
        boolean vfr = fps > 0 && avg > 0 && Math.abs(avg - fps) / fps > 0.02;
        if (duration <= 0) duration = num(v.path("duration"), 0);

        String pix = v.path("pix_fmt").asText("");
        int depth = (int) num(v.path("bits_per_raw_sample"), 0);
        if (depth == 0) depth = pix.contains("10") ? 10 : pix.contains("12") ? 12 : 8;
        String transfer = v.path("color_transfer").asText("");
        String primaries = v.path("color_primaries").asText("");
        String space = v.path("color_space").asText("");
        boolean hdr = transfer.equals("smpte2084") || transfer.equals("arib-std-b67")
                || (depth >= 10 && primaries.equals("bt2020"));

        int rotation = rotationOf(v);
        int sarN = 1, sarD = 1;
        String sar = v.path("sample_aspect_ratio").asText("");
        if (sar.contains(":")) {
            try {
                sarN = Integer.parseInt(sar.split(":")[0]);
                sarD = Integer.parseInt(sar.split(":")[1]);
            } catch (NumberFormatException ignored) { sarN = 1; sarD = 1; }
        }
        return new ProbeInfo(formatName, fileBytes, duration, containerBr,
                true, v.path("codec_name").asText(""), v.path("profile").asText(""), pix, depth,
                v.path("width").asInt(0), v.path("height").asInt(0), rotation, fps, vfr,
                (long) num(v.path("bit_rate"), 0), (long) num(v.path("nb_frames"), 0),
                transfer, primaries, space, hdr,
                a != null, a == null ? "" : a.path("codec_name").asText(""), a == null ? "" : a.path("profile").asText(""),
                a == null ? 0 : a.path("channels").asInt(0), a == null ? 0 : (int) num(a.path("sample_rate"), 0),
                a == null ? 0 : (long) num(a.path("bit_rate"), 0),
                videos, audios, total, false, sarN, sarD);
    }

    /** Container format tokens as a set ("mov,mp4,m4a,3gp,3g2,mj2" → six tokens). */
    public static boolean formatAccepted(String formatName) {
        if (formatName == null || formatName.isBlank()) return false;
        for (String tok : formatName.toLowerCase(Locale.ROOT).split(",")) {
            if (ACCEPTED_FORMAT_TOKENS.contains(tok.trim())) return true;
        }
        return false;
    }

    static int rotationOf(JsonNode v) {
        double rot = Double.NaN;
        for (JsonNode sd : v.path("side_data_list")) {
            if (sd.has("rotation")) { rot = sd.path("rotation").asDouble(0); break; }
        }
        if (Double.isNaN(rot) && v.path("tags").has("rotate")) {
            try { rot = Double.parseDouble(v.path("tags").path("rotate").asText("0")); } catch (NumberFormatException ignored) { rot = 0; }
        }
        if (Double.isNaN(rot)) return 0;
        int r = (int) Math.round(rot);
        r = ((r % 360) + 360) % 360;
        return (r == 90 || r == 180 || r == 270) ? r : 0;
    }

    static double rate(String s) {
        if (s == null || s.isBlank() || s.equals("0/0")) return 0;
        try {
            if (s.contains("/")) {
                String[] p = s.split("/");
                double d = Double.parseDouble(p[1]);
                return d == 0 ? 0 : Double.parseDouble(p[0]) / d;
            }
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static double num(JsonNode n, double fallback) {
        if (n == null || n.isMissingNode() || n.isNull()) return fallback;
        if (n.isNumber()) return n.asDouble();
        try { return Double.parseDouble(n.asText("")); } catch (NumberFormatException e) { return fallback; }
    }
}
