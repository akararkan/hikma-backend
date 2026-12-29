package ak.dev.nibras.app.search.enrich;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.text.TextNormalizer;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

import java.util.*;

/**
 * One layer at a time, each with its own state (PENDING / DONE / SKIPPED_LOW_QUALITY / FAILED) so a failure in one layer never
 * touches another, and search keeps working from caption and tags whatever happens here (spec §5.2).
 *
 * <p>Quality gates are the point: a layer is indexed only when its language is one the engine has been MEASURED good enough for
 * ({@code ocr-languages}, {@code asr-languages}) and its confidence clears the threshold. A transcript below the gate is stored
 * as {@code SKIPPED_LOW_QUALITY} with no text — "garbage in the index" costs precision for every query.</p>
 */
@Slf4j
public class EnrichmentPipeline {

    public enum Layer { OCR, ASR }

    private final SearchProperties props;
    private final EnrichmentStore store;
    private final Providers.OcrProvider ocr;
    private final Providers.AsrProvider asr;
    private final Providers.MediaSource media;
    private final MeterRegistry meters;

    public EnrichmentPipeline(SearchProperties props, EnrichmentStore store, Providers.OcrProvider ocr, Providers.AsrProvider asr,
                              Providers.MediaSource media, MeterRegistry meters) {
        this.props = props; this.store = store; this.ocr = ocr; this.asr = asr; this.media = media; this.meters = meters;
    }

    public boolean enabled(Layer layer) {
        return layer == Layer.OCR ? props.getEnrichment().isOcr() && ocr.available() : props.getEnrichment().isAsr() && asr.available();
    }

    /** @return the final state of the layer */
    public String run(Layer layer, String contentType, UUID id, String contentLanguage) {
        String name = layer.name();
        try {
            if (!enabled(layer)) return "ABSENT";
            SearchProperties.Enrichment cfg = props.getEnrichment();
            if (layer == Layer.OCR) {
                if (contentLanguage != null && !cfg.getOcrLanguages().contains(contentLanguage)) return skip(contentType, id, name, "LANGUAGE_NOT_MEASURED");
                List<byte[]> frames = media.frames(contentType, id, cfg.getMaxOcrFrames());
                if (frames.isEmpty()) return "ABSENT";
                LinkedHashSet<String> lines = new LinkedHashSet<>();             // identical text on consecutive frames is one piece of text
                double conf = 0;
                int n = 0;
                for (byte[] f : frames) {
                    Providers.OcrResult r = ocr.recognize(f, "eng");
                    if (r.text().isBlank()) continue;
                    conf += r.confidence(); n++;
                    for (String l : r.text().split("\n")) { String t = l.strip(); if (t.length() >= 2) lines.add(t); }
                }
                double mean = n == 0 ? 0 : conf / n;
                if (lines.isEmpty()) { store.save(contentType, id, name, "DONE", "", 0, contentLanguage, null, true); return "DONE"; }
                if (mean < cfg.getOcrMinConfidence()) return skip(contentType, id, name, "LOW_CONFIDENCE");
                store.save(contentType, id, name, "DONE", String.join(" ", lines), mean / 100.0, contentLanguage, null, true);
                meters.counter("search.enrich", "layer", name, "state", "done").increment();
                return "DONE";
            }
            byte[] audio = media.audio(contentType, id);
            if (audio == null) return "ABSENT";
            Providers.AsrResult r = asr.transcribe(audio, contentLanguage);
            String lang = r.language() != null ? r.language() : contentLanguage;
            if (lang == null || !cfg.getAsrLanguages().contains(lang)) return skip(contentType, id, name, "LANGUAGE_NOT_MEASURED");
            if (r.confidence() < cfg.getAsrMinConfidence()) return skip(contentType, id, name, "LOW_CONFIDENCE");
            store.save(contentType, id, name, "DONE", TextNormalizer.strict(r.text()).isEmpty() ? "" : r.text(), r.confidence(), lang, null, true);
            meters.counter("search.enrich", "layer", name, "state", "done").increment();
            return "DONE";
        } catch (Exception e) {
            // a failure is recorded against this layer only; the caller decides whether to retry
            store.save(contentType, id, name, "FAILED", null, 0, contentLanguage, trim(e.getMessage()), true);
            meters.counter("search.enrich", "layer", name, "state", "failed").increment();
            log.warn("[SEARCH] enrichment {} failed for {} {}: {}", name, contentType, id, e.getMessage());
            return "FAILED";
        }
    }

    private String skip(String type, UUID id, String layer, String why) {
        store.save(type, id, layer, "SKIPPED_LOW_QUALITY", null, 0, null, why, true);
        meters.counter("search.enrich", "layer", layer, "state", "skipped").increment();
        return "SKIPPED_LOW_QUALITY";
    }

    private static String trim(String s) { return s == null ? null : s.length() > 300 ? s.substring(0, 300) : s; }
}
