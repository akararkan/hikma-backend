package ak.dev.nibras.app.chat.voice;

import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.media.service.FfmpegRunner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The voice "worker step" (spec §3.3). Given any recorded audio file it:
 * <ol>
 *   <li>checks, with ffprobe, that the file really has audio and NO video stream;</li>
 *   <li>decodes it once to mono PCM to measure the REAL duration (never trusting a container header, which
 *       browser recorders often leave empty) and the waveform;</li>
 *   <li>enforces the length limits;</li>
 *   <li>normalises to one playback format every client supports — AAC in an m4a container, mono, ~48 kbps —
 *       with ALL metadata stripped (no location, no device tags, no chapters).</li>
 * </ol>
 * FFmpeg is only ever started with an argument array (no shell), with a protocol whitelist of {@code file}, so a
 * crafted file cannot make it open a URL or another local path.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VoiceNormalizer {

    /** PCM decode rate for measuring: low enough to be cheap, high enough for speech peaks. */
    private static final int PCM_RATE = 8000;

    private final FfmpegRunner ffmpeg;
    private final ChatMediaProperties props;

    /** @param file normalised m4a (caller uploads then deletes it); @param durationMs measured, not declared */
    public record Normalized(Path file, int durationMs, byte[] waveform, boolean noSound, long sizeBytes) {}

    public Normalized normalize(Path input, Path workDir) {
        ChatMediaProperties.Voice v = props.getVoice();
        ChatMediaProperties.Limits lim = props.getLimits();
        if (!ffmpeg.ffmpegAvailable() || !ffmpeg.ffprobeAvailable()) {
            throw new VoiceException(VoiceException.ENGINE_DOWN, "Voice processing is temporarily unavailable.", false);
        }
        int timeout = v.getFfmpegTimeoutSeconds();

        // 1. streams: audio yes, video no.
        String streams = ffmpeg.runForOutput(List.of(ffmpeg.ffprobeBin(), "-v", "error", "-protocol_whitelist", "file",
                "-show_entries", "stream=codec_type", "-of", "csv=p=0", input.toString()), 20);
        if (streams == null) throw new VoiceException(VoiceException.UNREADABLE, "This audio file could not be read.", true);
        boolean hasAudio = false, hasVideo = false;
        for (String line : streams.split("\\R")) {
            String t = line.trim();
            if (t.equals("audio")) hasAudio = true;
            if (t.equals("video")) hasVideo = true;
        }
        if (!hasAudio || hasVideo) throw new VoiceException(VoiceException.NOT_AUDIO, "This is not a voice recording.", true);

        // 2. decode once to mono PCM: real duration + waveform.
        Path pcm = workDir.resolve("probe.pcm");
        FfmpegRunner.RunResult dec = ffmpeg.run(new ArrayList<>(List.of(ffmpeg.ffmpegBin(), "-nostdin", "-v", "error",
                "-protocol_whitelist", "file", "-i", input.toString(), "-map", "0:a:0", "-vn", "-sn", "-dn",
                "-ac", "1", "-ar", String.valueOf(PCM_RATE), "-f", "s16le", "-y", pcm.toString())), timeout);
        if (dec.timedOut()) throw new VoiceException(VoiceException.ENGINE_DOWN, "Voice processing timed out.", false);
        if (!dec.ok()) throw new VoiceException(VoiceException.UNREADABLE, "This audio file could not be decoded.", true);
        byte[] pcmBytes;
        try {
            pcmBytes = Files.readAllBytes(pcm);
        } catch (IOException e) {
            throw new VoiceException(VoiceException.ENGINE_DOWN, "Voice processing failed.", false);
        } finally {
            try { Files.deleteIfExists(pcm); } catch (IOException ignored) { /* temp dir is cleaned by the caller */ }
        }
        long durationMs = WaveformMath.durationMs(pcmBytes.length, PCM_RATE);
        if (durationMs < lim.getVoiceMinMillis()) throw new VoiceException(VoiceException.TOO_SHORT, "The recording is too short.", true);
        if (durationMs > lim.getVoiceMaxSeconds() * 1000L + 1000L) {
            throw new VoiceException(VoiceException.TOO_LONG, "The recording is longer than " + (lim.getVoiceMaxSeconds() / 60) + " minutes.", true);
        }
        byte[] waveform = WaveformMath.fromPcm16(pcmBytes, v.getWaveformBuckets());

        // 3. normalise: mono AAC-LC in an m4a container, no metadata at all.
        Path out = workDir.resolve("voice.m4a");
        List<String> cmd = new ArrayList<>(List.of(ffmpeg.ffmpegBin(), "-nostdin", "-v", "error",
                "-protocol_whitelist", "file", "-i", input.toString(), "-map", "0:a:0", "-vn", "-sn", "-dn",
                "-map_metadata", "-1", "-map_chapters", "-1", "-fflags", "+bitexact", "-flags:a", "+bitexact"));
        if (v.isNormalizeLoudness()) { cmd.add("-af"); cmd.add("loudnorm=I=-16:TP=-1.5:LRA=11"); }
        cmd.addAll(List.of("-c:a", "aac", "-b:a", v.getTargetBitrateKbps() + "k", "-ac", "1", "-ar", String.valueOf(v.getSampleRateHz()),
                "-movflags", "+faststart", "-f", "ipod", "-y", out.toString()));
        FfmpegRunner.RunResult enc = ffmpeg.run(cmd, timeout);
        if (enc.timedOut()) throw new VoiceException(VoiceException.ENGINE_DOWN, "Voice processing timed out.", false);
        long size;
        try {
            size = enc.ok() ? Files.size(out) : 0;
        } catch (IOException e) {
            size = 0;
        }
        if (size <= 0) throw new VoiceException(VoiceException.UNREADABLE, "The recording could not be converted.", true);

        return new Normalized(out, (int) Math.min(Integer.MAX_VALUE, durationMs), waveform,
                WaveformMath.isSilent(waveform, v.getSilencePeakThreshold()), size);
    }
}
