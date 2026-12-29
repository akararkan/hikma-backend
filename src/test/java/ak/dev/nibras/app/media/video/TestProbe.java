package ak.dev.nibras.app.media.video;

/** Builds {@link ProbeInfo} values for planner tests: a sensible phone H.264 file, tweaked field by field. */
final class TestProbe {

    String format = "mov,mp4,m4a,3gp,3g2,mj2";
    long size = 20_000_000L;
    double duration = 30;
    long containerBitrate = 0;
    String vcodec = "h264", vprofile = "High", pix = "yuv420p";
    int depth = 8, width = 1920, height = 1080, rotation = 0;
    double fps = 30;
    boolean vfr = false;
    long vBitrate = 8_000_000L;
    String transfer = "bt709", primaries = "bt709";
    boolean hdr = false;
    boolean audio = true;
    String acodec = "aac", aprofile = "LC";
    int channels = 2;
    long aBitrate = 128_000L;
    int sarN = 1, sarD = 1;

    static TestProbe phone() { return new TestProbe(); }

    TestProbe size(long v) { size = v; return this; }
    TestProbe duration(double v) { duration = v; return this; }
    TestProbe dims(int w, int h) { width = w; height = h; return this; }
    TestProbe fps(double v) { fps = v; return this; }
    TestProbe vbr(long v) { vBitrate = v; return this; }
    TestProbe codec(String c, String profile, String pixFmt, int bits) { vcodec = c; vprofile = profile; pix = pixFmt; depth = bits; return this; }
    TestProbe rotation(int r) { rotation = r; return this; }
    TestProbe vfr(boolean v) { vfr = v; return this; }
    TestProbe hdr(String trc) { hdr = true; transfer = trc; primaries = "bt2020"; depth = 10; pix = "yuv420p10le"; return this; }
    TestProbe noAudio() { audio = false; acodec = ""; channels = 0; aBitrate = 0; return this; }
    TestProbe audio(String codec, int ch, long bitrate) { audio = true; acodec = codec; channels = ch; aBitrate = bitrate; return this; }
    TestProbe sar(int n, int d) { sarN = n; sarD = d; return this; }

    ProbeInfo build() {
        return new ProbeInfo(format, size, duration, containerBitrate, true, vcodec, vprofile, pix, depth, width, height, rotation, fps, vfr,
                vBitrate, (long) (duration * fps), transfer, primaries, "bt709", hdr, audio, acodec, aprofile, channels, 48000, aBitrate,
                1, audio ? 1 : 0, audio ? 2 : 1, false, sarN, sarD);
    }
}
