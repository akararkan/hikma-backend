package ak.dev.nibras.app.search.enrich;

import ak.dev.nibras.app.search.SearchProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class EnrichmentConfig {

    @Bean
    public Providers.OcrProvider ocrProvider(SearchProperties props) {
        return "tesseract".equalsIgnoreCase(props.getEnrichment().getOcrProvider()) ? new TesseractOcrProvider("tesseract", 20) : new Providers.NoOpOcr();
    }

    @Bean
    public Providers.AsrProvider asrProvider(SearchProperties props) { return new Providers.NoOpAsr(); }

    @Bean
    public Providers.MediaSource mediaSource() { return new Providers.NoMediaSource(); }

    @Bean
    public EnrichmentPipeline enrichmentPipeline(SearchProperties props, EnrichmentStore store, Providers.OcrProvider ocr, Providers.AsrProvider asr,
                                                 Providers.MediaSource media, MeterRegistry meters) {
        return new EnrichmentPipeline(props, store, ocr, asr, media, meters);
    }
}
