package ak.dev.nibras.app.search.enrich;

import ak.dev.nibras.app.search.SearchProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Per-layer states, quality gates and failure isolation (spec §5.2) with FAKE engines; plus a real tesseract smoke test when installed. */
class EnrichmentPipelineTest {

    final SearchProperties props = new SearchProperties();
    final EnrichmentStore store = mock(EnrichmentStore.class);
    final UUID id = UUID.randomUUID();

    EnrichmentPipeline pipeline(Providers.OcrProvider ocr, Providers.AsrProvider asr, Providers.MediaSource media) {
        return new EnrichmentPipeline(props, store, ocr, asr, media, new SimpleMeterRegistry());
    }

    static Providers.OcrProvider ocr(String text, double conf) {
        return new Providers.OcrProvider() {
            public String name() { return "fake"; } public boolean available() { return true; }
            public Providers.OcrResult recognize(byte[] image, String lang) { return new Providers.OcrResult(text, conf); }
        };
    }
    static Providers.AsrProvider asr(String text, double conf, String lang) {
        return new Providers.AsrProvider() {
            public String name() { return "fake"; } public boolean available() { return true; }
            public Providers.AsrResult transcribe(byte[] audio, String l) { return new Providers.AsrResult(text, conf, lang); }
        };
    }
    static Providers.MediaSource frames(int n) {
        return new Providers.MediaSource() {
            public List<byte[]> frames(String t, UUID i, int max) { List<byte[]> l = new ArrayList<>(); for (int k = 0; k < n; k++) l.add(new byte[]{1}); return l; }
            public byte[] audio(String t, UUID i) { return new byte[]{1}; }
        };
    }

    @Test void disabledByDefaultAndNoEngineMeansTheLayerIsAbsent() {
        EnrichmentPipeline p = pipeline(new Providers.NoOpOcr(), new Providers.NoOpAsr(), new Providers.NoMediaSource());
        assertFalse(p.enabled(EnrichmentPipeline.Layer.OCR));
        assertEquals("ABSENT", p.run(EnrichmentPipeline.Layer.OCR, "POST", id, "en"));
        assertEquals("ABSENT", p.run(EnrichmentPipeline.Layer.ASR, "POST", id, "en"));
        verifyNoInteractions(store);
    }

    @Test void ocrDedupesRepeatedTextAcrossFramesAndPassesItsGate() {
        props.getEnrichment().setOcr(true);
        EnrichmentPipeline p = pipeline(ocr("WELCOME TO THE FESTIVAL\nWELCOME TO THE FESTIVAL", 88), new Providers.NoOpAsr(), frames(3));
        assertEquals("DONE", p.run(EnrichmentPipeline.Layer.OCR, "POST", id, "en"));
        verify(store).save(eq("POST"), eq(id), eq("OCR"), eq("DONE"), eq("WELCOME TO THE FESTIVAL"), anyDouble(), eq("en"), isNull(), eq(true));
    }

    @Test void lowConfidenceAndUnmeasuredLanguagesAreSkippedAndNothingIsIndexed() {
        props.getEnrichment().setOcr(true);
        EnrichmentPipeline low = pipeline(ocr("blurry text here", 31), new Providers.NoOpAsr(), frames(1));
        assertEquals("SKIPPED_LOW_QUALITY", low.run(EnrichmentPipeline.Layer.OCR, "POST", id, "en"));
        verify(store).save(eq("POST"), eq(id), eq("OCR"), eq("SKIPPED_LOW_QUALITY"), isNull(), eq(0.0), isNull(), eq("LOW_CONFIDENCE"), eq(true));
        reset(store);
        EnrichmentPipeline ar = pipeline(ocr("نص جيد", 95), new Providers.NoOpAsr(), frames(1));
        assertEquals("SKIPPED_LOW_QUALITY", ar.run(EnrichmentPipeline.Layer.OCR, "POST", id, "ar"), "Arabic OCR was not measured here (English data only)");
        verify(store).save(eq("POST"), eq(id), eq("OCR"), eq("SKIPPED_LOW_QUALITY"), isNull(), eq(0.0), isNull(), eq("LANGUAGE_NOT_MEASURED"), eq(true));
    }

    @Test void asrIsGatedByMeasuredLanguageAndConfidence() {
        props.getEnrichment().setAsr(true);
        assertEquals("SKIPPED_LOW_QUALITY", pipeline(new Providers.NoOpOcr(), asr("hello there", 0.95, "ckb"), frames(1)).run(EnrichmentPipeline.Layer.ASR, "POST", id, "ckb"), "no language is measured good by default");
        props.getEnrichment().setAsrLanguages(List.of("en"));
        assertEquals("SKIPPED_LOW_QUALITY", pipeline(new Providers.NoOpOcr(), asr("hello there", 0.5, "en"), frames(1)).run(EnrichmentPipeline.Layer.ASR, "POST", id, "en"));
        assertEquals("DONE", pipeline(new Providers.NoOpOcr(), asr("hello there", 0.93, "en"), frames(1)).run(EnrichmentPipeline.Layer.ASR, "POST", id, "en"));
    }

    @Test void aFailureIsRecordedAgainstItsLayerOnlyAndNeverThrows() {
        props.getEnrichment().setOcr(true);
        Providers.OcrProvider boom = new Providers.OcrProvider() {
            public String name() { return "boom"; } public boolean available() { return true; }
            public Providers.OcrResult recognize(byte[] i, String l) { throw new IllegalStateException("engine crashed"); }
        };
        assertEquals("FAILED", pipeline(boom, new Providers.NoOpAsr(), frames(1)).run(EnrichmentPipeline.Layer.OCR, "POST", id, "en"));
        verify(store).save(eq("POST"), eq(id), eq("OCR"), eq("FAILED"), isNull(), eq(0.0), eq("en"), contains("engine crashed"), eq(true));
        verify(store, never()).save(any(), any(), eq("ASR"), any(), any(), anyDouble(), any(), any(), anyBoolean());
    }

    @Test void tesseractParsesItsTsvOutput() {
        String tsv = "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"
                + "5\t1\t1\t1\t1\t1\t10\t10\t50\t20\t96.5\tHARBOUR\n5\t1\t1\t1\t1\t2\t70\t10\t50\t20\t91.0\tFESTIVAL\n5\t1\t1\t1\t2\t1\t10\t40\t50\t20\t-1\t\n5\t1\t1\t1\t2\t2\t10\t40\t50\t20\t88.0\tTONIGHT\n";
        Providers.OcrResult r = TesseractOcrProvider.parse(tsv);
        assertEquals("HARBOUR FESTIVAL\nTONIGHT", r.text());
        assertEquals((96.5 + 91 + 88) / 3, r.confidence(), 1e-6);
    }

    @Test void tesseractReallyReadsEnglishTextWhenInstalled() throws Exception {
        TesseractOcrProvider t = new TesseractOcrProvider("tesseract", 30);
        Assumptions.assumeTrue(t.available(), "tesseract is not installed here");
        BufferedImage img = new BufferedImage(900, 200, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE); g.fillRect(0, 0, 900, 200);
        g.setColor(Color.BLACK); g.setFont(new Font("SansSerif", Font.BOLD, 90)); g.drawString("HARBOUR FESTIVAL", 20, 130);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", out);
        Providers.OcrResult r = t.recognize(out.toByteArray(), "eng");
        assertTrue(r.text().toUpperCase().contains("HARBOUR"), "read: " + r.text());
        assertTrue(r.confidence() > 50, "confidence " + r.confidence());
    }
}
