package ak.dev.nibras.app.media.video;

/**
 * What ffprobe told us about one file, reduced to what the planner and the validators need (spec §4.1).
 * Immutable and free of any process handling, so planner tests can construct any source by hand.
 *
 * @param width,height     coded size BEFORE rotation; use {@link #orientedWidth()} / {@link #orientedHeight()} for display
 * @param rotation         display rotation in degrees {0, 90, 180, 270}
 * @param fps              nominal rate (r_frame_rate) — what constant-frame-rate conversion keeps
 * @param vfr              true when the average rate deviates from the nominal one
 * @param hdr              PQ / HLG transfer or 10-bit+ wide-gamut that must be tone-mapped to SDR BT.709
 */
public record ProbeInfo(
        String formatName, long sizeBytes, double durationS, long containerBitrate,
        boolean hasVideo, String vcodec, String vprofile, String pixFmt, int bitDepth,
        int width, int height, int rotation, double fps, boolean vfr, long vBitrate, long nbFrames,
        String colorTransfer, String colorPrimaries, String colorSpace, boolean hdr,
        boolean hasAudio, String acodec, String aprofile, int aChannels, int aSampleRate, long aBitrate,
        int videoStreams, int audioStreams, int totalStreams, boolean attachedPicOnly,
        int sarNum, int sarDen) {

    public int orientedWidth()  { return rotation == 90 || rotation == 270 ? height : width; }
    public int orientedHeight() { return rotation == 90 || rotation == 270 ? width : height; }
    public int shortEdge() { return Math.min(orientedWidth(), orientedHeight()); }

    /** Effective video bitrate: the stream's own, else the container's minus audio, else size / duration. */
    public long effectiveVideoBitrate() {
        if (vBitrate > 0) return vBitrate;
        if (containerBitrate > 0) return Math.max(1, containerBitrate - Math.max(0, aBitrate));
        return durationS > 0 ? (long) (sizeBytes * 8 / durationS) : 0;
    }

    /** Bits per pixel per frame — the source's compression efficiency (spec §4.2). */
    public double bpp() {
        double px = (double) width * height * Math.max(1.0, fps);
        return px <= 0 ? 0 : effectiveVideoBitrate() / px;
    }

    public boolean squarePixels() { return sarNum <= 0 || sarDen <= 0 || sarNum == sarDen; }
}
