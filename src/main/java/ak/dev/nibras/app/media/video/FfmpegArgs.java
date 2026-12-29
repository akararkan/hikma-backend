package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.VideoModel.Plan;
import ak.dev.nibras.app.media.video.VideoModel.RungPlan;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Every ffmpeg / ffprobe command line of the pipeline, built as argument arrays (never a shell string, spec §13) and
 * kept pure so the exact flags are unit-tested without spawning a process.
 *
 * <p>Security: every input is opened with {@code -protocol_whitelist file,pipe} (no network, no {@code concat:} /
 * {@code subfile:} tricks) and {@code -format_whitelist} naming only the container demuxers a camera or editor produces —
 * so a crafted playlist, concat script or image sequence posing as a video is refused by the demuxer itself, before any
 * of its contents is read.</p>
 */
public final class FfmpegArgs {

    private FfmpegArgs() { }

    public static final String PROTOCOLS = "file,pipe";
    public static final String FORMATS = "mov,mp4,m4a,3gp,3g2,mj2,matroska,webm,avi,mpegts,flv";

    /** Capabilities of the running ffmpeg build that change which command is valid. */
    public record Caps(boolean libx264, boolean libsvtav1, boolean libvmaf, boolean zscale, boolean tonemap, boolean aac, int major,
                       boolean lut3d, String hdrLutDir) {
        /** Pre-LUT arity: no 3D-LUT tone mapping (tests, callers that never probed for it). */
        public Caps(boolean libx264, boolean libsvtav1, boolean libvmaf, boolean zscale, boolean tonemap, boolean aac, int major) {
            this(libx264, libsvtav1, libvmaf, zscale, tonemap, aac, major, false, null);
        }

        /** HDR → SDR is possible by LUT: lut3d is present and the table directory is usable. */
        boolean lutToneMap() { return lut3d && hdrLutDir != null && !hdrLutDir.isBlank(); }
    }

    public static List<String> probe(String ffprobe, Path file) {
        return List.of(ffprobe, "-v", "error", "-hide_banner",
                "-protocol_whitelist", PROTOCOLS, "-format_whitelist", FORMATS,
                "-show_format", "-show_streams", "-of", "json", file.toString());
    }

    /** I-frame timestamps only — cheap (no decode): used to check GOP regularity of a would-be remux. */
    public static List<String> keyframes(String ffprobe, Path file) {
        return List.of(ffprobe, "-v", "error", "-hide_banner", "-protocol_whitelist", PROTOCOLS, "-format_whitelist", FORMATS,
                "-select_streams", "v:0", "-skip_frame", "nokey", "-show_entries", "frame=pts_time,pkt_pts_time",
                "-of", "csv=p=0", file.toString());
    }

    /** The common prefix of an input: whitelists, optional accurate seek + length, then the file. */
    private static void input(List<String> c, Path src, Double ss, Double t) {
        c.add("-protocol_whitelist"); c.add(PROTOCOLS);
        c.add("-format_whitelist"); c.add(FORMATS);
        if (ss != null) { c.add("-ss"); c.add(fmt(ss)); }
        if (t != null) { c.add("-t"); c.add(fmt(t)); }
        c.add("-i"); c.add(src.toString());
    }

    private static List<String> base(String ffmpeg) {
        return new ArrayList<>(List.of(ffmpeg, "-hide_banner", "-nostdin", "-y", "-loglevel", "error"));
    }

    // ── the filter chain (shared by the encoder and the VMAF reference so both see the same pictures) ─────────

    /**
     * @param reference true for the VMAF reference path: scaled with bicubic (the neutral kernel libvmaf's models were
     *                  trained against) instead of the encoder's lanczos, so the metric is not flattered by sharing a kernel.
     */
    public static String filterChain(ProbeInfo p, Plan plan, RungPlan r, Caps caps, boolean reference) {
        List<String> f = new ArrayList<>();
        boolean sizeDiffers = r.width() != p.orientedWidth() || r.height() != p.orientedHeight() || !p.squarePixels();
        if (sizeDiffers) f.add("scale=" + r.width() + ":" + r.height() + ":flags=" + (reference ? "bicubic" : "lanczos"));
        if (plan.toneMapHdr()) f.addAll(toneMap(p, caps));
        // constant frame rate at the NOMINAL source rate (never retime to 30): only convert when it differs
        double nominal = p.fps() > 0 ? p.fps() : r.fps();
        if (p.vfr() || Math.abs(r.fps() - nominal) > 0.01) f.add("fps=" + fmt(r.fps()));
        f.add("setsar=1");
        f.add("format=yuv420p");
        return String.join(",", f);
    }

    /**
     * HDR → SDR BT.709 (spec §8): never "truncate to 8-bit". With zscale (libzimg) the canonical hable pipeline; without it
     * only HLG has an acceptable approximation (BT.2020 primaries → BT.709 on the HLG signal, which is backwards-compatible
     * with SDR). PQ without zscale cannot be done honestly — {@code null}-chain callers must fail the job, see {@link #canToneMap}.
     */
    static List<String> toneMap(ProbeInfo p, Caps caps) {
        if (caps.zscale() && caps.tonemap()) {
            return List.of("zscale=t=linear:npl=100", "format=gbrpf32le", "zscale=p=bt709",
                    "tonemap=tonemap=hable:desat=0", "zscale=t=bt709:m=bt709:r=tv");
        }
        if (caps.lutToneMap()) return lutChain(isHlg(p) ? HdrLut.Kind.HLG : HdrLut.Kind.PQ, caps.hdrLutDir());
        if (isHlg(p)) {
            return List.of("colorspace=all=bt709:iall=bt2020:itrc=bt2020-10:ispace=bt2020nc:fast=0");
        }
        return List.of();
    }

    /**
     * The 3D-LUT chain (see {@link HdrLut}): BT.2020 YUV → 16-bit planar RGB → {@code lut3d} (the whole tone map + gamut +
     * transfer) → BT.709 limited-range YUV. The matrices are named explicitly so an untagged HDR stream is still read as
     * BT.2020 and the output is unambiguously BT.709 (the encoder tags it the same way).
     */
    static List<String> lutChain(HdrLut.Kind kind, String dir) {
        String cube = dir.replace("\\", "/") + "/" + kind.name().toLowerCase(java.util.Locale.ROOT) + "-v1-" + HdrLut.SIZE + ".cube";
        return List.of("scale=in_color_matrix=bt2020:in_range=tv:flags=bicubic+accurate_rnd+full_chroma_int",
                "format=gbrp16le",
                "lut3d=file='" + escapeFilterValue(cube) + "':interp=tetrahedral",
                "scale=out_color_matrix=bt709:out_range=tv:flags=bicubic+accurate_rnd+full_chroma_int",
                // swscale converts the matrix but leaves the frame's SOURCE transfer/primaries tags (PQ/HLG) in place, and the
                // encoder would copy them into the SDR file; say what the pixels now are
                "setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=tv");
    }

    /** Inside single quotes every character is literal except the quote itself, written as {@code '\\''}. */
    static String escapeFilterValue(String v) { return v.replace("'", "'\\''"); }

    public static boolean canToneMap(ProbeInfo p, Caps caps) {
        return !p.hdr() || (caps.zscale() && caps.tonemap()) || caps.lutToneMap() || isHlg(p);
    }

    static boolean isHlg(ProbeInfo p) { return "arib-std-b67".equals(p.colorTransfer()); }

    // ── encode ────────────────────────────────────────────────────────────────────────────────────────────

    /** One x264 encode of a rung (or of a sample chunk when {@code ss}/{@code t} are given; samples carry no audio). */
    public static List<String> encodeH264(String ffmpeg, Path src, Path out, ProbeInfo p, Plan plan, RungPlan r, Caps caps,
                                          int crf, double ceilingFactor, String preset, Double ss, Double t, boolean withAudio) {
        List<String> c = base(ffmpeg);
        input(c, src, ss, t);
        c.add("-map"); c.add("0:v:0");
        boolean audio = withAudio && p.hasAudio();
        if (audio) { c.add("-map"); c.add("0:a:0"); }
        c.add("-vf"); c.add(filterChain(p, plan, r, caps, false));
        c.add("-c:v"); c.add("libx264");
        c.add("-preset"); c.add(preset);
        c.add("-profile:v"); c.add("high");
        c.add("-level:v"); c.add(r.width() * (double) r.height() * r.fps() > 1920.0 * 1080 * 30.5 ? "4.2" : "4.1");
        c.add("-pix_fmt"); c.add("yuv420p");
        c.add("-crf"); c.add(String.valueOf(crf));
        long ceil = Math.max(100, Math.round(r.ceilingKbps() * ceilingFactor));
        c.add("-maxrate"); c.add(ceil + "k");
        c.add("-bufsize"); c.add((ceil * 2) + "k");
        gop(c, r);
        color(c);
        if (audio) audio(c, r);
        else c.add("-an");
        clean(c);
        c.add("-movflags"); c.add("+faststart");
        c.add(out.toString());
        return c;
    }

    /** Two-pass VBV (target-size mode, spec §7). Pass 1 writes the stats, pass 2 hits the bitrate. */
    public static List<String> twoPassFirst(String ffmpeg, Path src, ProbeInfo p, Plan plan, RungPlan r, Caps caps, Path logPrefix) {
        List<String> c = base(ffmpeg);
        input(c, src, null, null);
        c.add("-map"); c.add("0:v:0");
        c.add("-vf"); c.add(filterChain(p, plan, r, caps, false));
        c.add("-c:v"); c.add("libx264"); c.add("-preset"); c.add(r.preset());
        c.add("-b:v"); c.add(r.startKbps() + "k");
        c.add("-maxrate"); c.add(r.ceilingKbps() + "k"); c.add("-bufsize"); c.add((r.ceilingKbps() * 2) + "k");
        gop(c, r);
        c.add("-pass"); c.add("1"); c.add("-passlogfile"); c.add(logPrefix.toString());
        c.add("-an"); c.add("-f"); c.add("null"); c.add("-");
        return c;
    }

    public static List<String> twoPassSecond(String ffmpeg, Path src, Path out, ProbeInfo p, Plan plan, RungPlan r, Caps caps,
                                             Path logPrefix, double bitrateFactor) {
        List<String> c = base(ffmpeg);
        input(c, src, null, null);
        c.add("-map"); c.add("0:v:0");
        boolean audio = p.hasAudio();
        if (audio) { c.add("-map"); c.add("0:a:0"); }
        c.add("-vf"); c.add(filterChain(p, plan, r, caps, false));
        c.add("-c:v"); c.add("libx264"); c.add("-preset"); c.add(r.preset());
        c.add("-profile:v"); c.add("high"); c.add("-pix_fmt"); c.add("yuv420p");
        long kbps = Math.max(100, Math.round(r.startKbps() * bitrateFactor));
        c.add("-b:v"); c.add(kbps + "k");
        c.add("-maxrate"); c.add(Math.round(kbps * 1.25) + "k"); c.add("-bufsize"); c.add(Math.round(kbps * 2.5) + "k");
        gop(c, r);
        c.add("-pass"); c.add("2"); c.add("-passlogfile"); c.add(logPrefix.toString());
        color(c);
        if (audio) audio(c, r); else c.add("-an");
        clean(c);
        c.add("-movflags"); c.add("+faststart");
        c.add(out.toString());
        return c;
    }

    /** AV1 promotion encode (spec §6): same filter chain, SVT-AV1 CRF, MP4. */
    public static List<String> encodeAv1(String ffmpeg, Path src, Path out, ProbeInfo p, Plan plan, RungPlan r, Caps caps,
                                         int crf, int preset, boolean withAudio) {
        List<String> c = base(ffmpeg);
        input(c, src, null, null);
        c.add("-map"); c.add("0:v:0");
        boolean audio = withAudio && p.hasAudio();
        if (audio) { c.add("-map"); c.add("0:a:0"); }
        c.add("-vf"); c.add(filterChain(p, plan, r, caps, false));
        c.add("-c:v"); c.add("libsvtav1"); c.add("-preset"); c.add(String.valueOf(preset));
        c.add("-crf"); c.add(String.valueOf(crf));
        c.add("-g"); c.add(String.valueOf(Math.max(1, (int) Math.round(r.fps() * 2))));
        c.add("-pix_fmt"); c.add("yuv420p");
        color(c);
        if (audio) audio(c, r); else c.add("-an");
        clean(c);
        c.add("-movflags"); c.add("+faststart");
        c.add(out.toString());
        return c;
    }

    /** Stream-copy into a fresh container: metadata, chapters, data and subtitle streams dropped; only the first A/V mapped. */
    public static List<String> remux(String ffmpeg, Path src, Path out, ProbeInfo p, RungPlan r) {
        List<String> c = base(ffmpeg);
        input(c, src, null, null);
        c.add("-map"); c.add("0:v:0");
        boolean audio = p.hasAudio();
        if (audio) { c.add("-map"); c.add("0:a:0"); }
        c.add("-c:v"); c.add("copy");
        c.add("-tag:v"); c.add("avc1");
        if (audio) {
            if (r.audioCopy()) { c.add("-c:a"); c.add("copy"); }
            else audio(c, r);
        } else c.add("-an");
        clean(c);
        c.add("-movflags"); c.add("+faststart");
        c.add(out.toString());
        return c;
    }

    // ── HLS CMAF (spec §6): run with cwd = the rung's work dir, names relative, so manifests never embed local paths ──

    public static List<String> hlsFmp4(String ffmpeg, Path rungMp4, int segmentSeconds) {
        List<String> c = base(ffmpeg);
        c.add("-protocol_whitelist"); c.add(PROTOCOLS);
        c.add("-i"); c.add(rungMp4.toString());
        c.add("-map"); c.add("0"); c.add("-c"); c.add("copy");
        c.add("-map_metadata"); c.add("-1");
        c.add("-f"); c.add("hls");
        c.add("-hls_time"); c.add(String.valueOf(segmentSeconds));
        c.add("-hls_playlist_type"); c.add("vod");
        c.add("-hls_segment_type"); c.add("fmp4");
        c.add("-hls_flags"); c.add("independent_segments");
        c.add("-hls_fmp4_init_filename"); c.add("init.mp4");
        c.add("-hls_segment_filename"); c.add("segment_%d.m4s");
        c.add("playlist.m3u8");
        return c;
    }

    // ── VMAF (spec §5): [0] distorted, [1] reference passed through the SAME chain, bicubic ───────────────────

    public static List<String> vmaf(String ffmpeg, Path dist, Path src, ProbeInfo p, Plan plan, RungPlan r, Caps caps,
                                    Double ss, Double t, String logName, int threads, int subsample) {
        List<String> c = base(ffmpeg);
        c.add("-protocol_whitelist"); c.add(PROTOCOLS);
        c.add("-i"); c.add(dist.toString());
        input(c, src, ss, t);
        String lib = "libvmaf=log_fmt=json:log_path=" + logName + ":n_threads=" + Math.max(1, threads)
                + (subsample > 1 ? ":n_subsample=" + subsample : "");
        c.add("-filter_complex");
        c.add("[0:v]setpts=PTS-STARTPTS,format=yuv420p[d];[1:v]" + filterChain(p, plan, r, caps, true) + ",setpts=PTS-STARTPTS[r];[d][r]" + lib);
        c.add("-an"); c.add("-f"); c.add("null"); c.add("-");
        return c;
    }

    /** Cheap per-sample complexity scan (2 fps, 160 px wide) that picks the sample chunks: motion (YDIF) and brightness (YAVG). */
    public static List<String> scan(String ffmpeg, Path src) {
        List<String> c = base(ffmpeg);
        input(c, src, null, null);
        c.add("-map"); c.add("0:v:0"); c.add("-an");
        c.add("-vf"); c.add("fps=2,scale=160:-2,signalstats,metadata=print:file=-");
        c.add("-f"); c.add("null"); c.add("-");
        return c;
    }

    /** One poster candidate: a frame at {@code at} seconds, scaled down, as high-quality JPEG. */
    public static List<String> posterFrame(String ffmpeg, Path src, Path out, double at, int width) {
        List<String> c = base(ffmpeg);
        input(c, src, at, null);
        c.add("-map"); c.add("0:v:0"); c.add("-frames:v"); c.add("1");
        c.add("-vf"); c.add("scale='min(" + width + ",iw)':-2:flags=lanczos,format=yuvj420p");
        c.add("-q:v"); c.add("2"); c.add("-map_metadata"); c.add("-1");
        c.add(out.toString());
        return c;
    }

    // ── shared pieces ─────────────────────────────────────────────────────────────────────────────────────

    private static void gop(List<String> c, RungPlan r) {
        int g = Math.max(2, (int) Math.round(r.fps() * 2));            // 2-second GOP
        c.add("-g"); c.add(String.valueOf(g));
        c.add("-keyint_min"); c.add(String.valueOf(g));
        c.add("-sc_threshold"); c.add("0");                            // keyframes only on the grid: HLS rungs stay aligned
        c.add("-force_key_frames"); c.add("expr:gte(t,n_forced*2)");
    }

    private static void color(List<String> c) {
        c.add("-color_primaries"); c.add("bt709");
        c.add("-color_trc"); c.add("bt709");
        c.add("-colorspace"); c.add("bt709");
        c.add("-color_range"); c.add("tv");
    }

    private static void audio(List<String> c, RungPlan r) {
        if (r.audioCopy()) {                                           // AAC ≥ 128 kbps: copy, no generation loss (spec §4.3)
            c.add("-c:a"); c.add("copy");
            return;
        }
        c.add("-c:a"); c.add("aac");
        c.add("-b:a"); c.add(Math.max(32, r.audioKbps()) + "k");
        c.add("-ac"); c.add(r.mono() ? "1" : "2");
    }

    /** No private metadata in any public file (rule 8): global tags, chapters, subtitles and data streams are all dropped. */
    private static void clean(List<String> c) {
        c.add("-map_metadata"); c.add("-1");
        c.add("-map_chapters"); c.add("-1");
        c.add("-sn"); c.add("-dn");
        c.add("-metadata:s:v:0"); c.add("encoder=");                   // libx264 stamps "Lavc libx264" per stream: clear it
        c.add("-metadata:s:a:0"); c.add("encoder=");
        c.add("-fflags"); c.add("+bitexact");
        c.add("-flags:v"); c.add("+cgop+bitexact");                    // closed GOPs; no encoder-version tag
        c.add("-flags:a"); c.add("+bitexact");
    }

    static String fmt(double v) { return String.format(Locale.ROOT, "%.3f", v).replaceAll("\\.?0+$", ""); }
}
