package ak.dev.nibras.app.moderation.text.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Counts only (BRIEF 7.7): decisions per action, language and surface (fixed vocabularies), model latency and failures, guard calls and failures,
 * rescans, appeals and overturns. No text, no score, no word, no user id, no decision id: a tag value is always one of a short fixed list.
 */
@Component
public class TextModMetrics {

    private final MeterRegistry registry;

    public TextModMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void decision(String action, String lang, String surface, String mode) {
        registry.counter("modtext.decisions", "action", action, "lang", lang, "surface", surface, "mode", mode).increment();
    }

    public void count(String name) {
        registry.counter("modtext." + name).increment();
    }

    public void count(String name, String tagKey, String tagValue) {
        registry.counter("modtext." + name, tagKey, tagValue).increment();
    }

    public void modelLatency(Duration d) {
        Timer.builder("modtext.model.latency").publishPercentiles(0.5, 0.95).register(registry).record(d);
    }
}
