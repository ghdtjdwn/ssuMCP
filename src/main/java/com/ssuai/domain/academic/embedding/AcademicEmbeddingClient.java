package com.ssuai.domain.academic.embedding;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.ssuai.global.resilience.GlobalLlmSpendBreaker;

/**
 * Calls Gemini's OpenAI-compatible {@code /embeddings} endpoint.
 *
 * <p>Reuses the same OpenAI-compatible REST approach the chat layer
 * ({@code OpenAiCompatibleProvider}) already uses, so chat and embeddings share
 * one provider-agnostic integration story and one credential (SSUAI_GEMINI_API_KEY).
 *
 * <p>Returns embeddings normalized to unit length and truncated to the configured
 * dimensions. gemini-embedding-001 uses Matryoshka Representation Learning, so a
 * 768-prefix of the 3072 vector stays meaningful; truncating client-side and
 * re-normalizing guarantees a fixed dimension regardless of whether the
 * OpenAI-compat layer honours the {@code dimensions} request field.
 *
 * <p>Never throws to callers: on any failure it returns an empty list so the
 * caller degrades to lexical-only search.
 */
@Component
public class AcademicEmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(AcademicEmbeddingClient.class);

    /** Global spend-breaker meter for corpus embedding requests. */
    private static final String SPEND_METER = "embedding";
    /** Global spend-breaker meter for search-query embedding requests. */
    private static final String QUERY_SPEND_METER = "embedding-query";
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    // 256 x 768-dim float vectors ≈ 0.8 MB, plus at most 256 x 512 chars of keys.
    private static final int QUERY_CACHE_SIZE = 256;
    private static final int MAX_CACHED_QUERY_CHARS = 512;

    private final AcademicEmbeddingProperties properties;
    private final RestClient restClient;
    private final GlobalLlmSpendBreaker spendBreaker;
    private final Map<String, float[]> queryVectors = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
                    return size() > QUERY_CACHE_SIZE;
                }
            });

    /** Convenience constructor for tests/back-compat: no global spend ceiling enforced. */
    public AcademicEmbeddingClient(AcademicEmbeddingProperties properties) {
        this(properties, GlobalLlmSpendBreaker.forTesting());
    }

    @Autowired
    public AcademicEmbeddingClient(AcademicEmbeddingProperties properties, GlobalLlmSpendBreaker spendBreaker) {
        this.properties = properties;
        this.spendBreaker = spendBreaker;
        this.restClient = RestClient.builder()
                .baseUrl(trimTrailingSlash(properties.getBaseUrl()))
                .build();
    }

    public boolean isUsable() {
        return properties.isUsable();
    }

    /** Embeds one query. Empty optional-like {@code float[0]} on failure. */
    public float[] embedQuery(String text) {
        String query = text == null ? "" : WHITESPACE.matcher(text.strip()).replaceAll(" ");
        float[] cached = queryVectors.get(query);
        if (cached != null) {
            return cached;
        }
        // A user is waiting: one attempt, then lexical search. The 429 backoff (30 s, doubling) is
        // for the background corpus refresh and held a request thread for minutes here.
        // Queries draw on their own meter so anonymous searches cannot use up the corpus refresh.
        List<float[]> result = embed(List.of(query), 0, QUERY_SPEND_METER);
        if (result.isEmpty()) {
            return new float[0];
        }
        if (query.length() <= MAX_CACHED_QUERY_CHARS) {
            queryVectors.put(query, result.getFirst());
        }
        return result.getFirst();
    }

    /**
     * Embeds texts in batches. Returns the successfully embedded <em>prefix</em>: as
     * many leading vectors as could be embedded before a batch failed (or all of them
     * on full success; empty if embeddings are disabled or the very first batch fails).
     *
     * <p>Returning the prefix instead of discarding everything is what lets a
     * persistence-backed caller warm the corpus incrementally under the Gemini free
     * tier's per-minute token (TPM) limit: a single corpus refresh can only fit a few
     * batches before it 429s, so each refresh must keep the batches it got rather than
     * throwing them away and re-embedding from scratch next time (prod 2026-06-29).
     */
    public List<float[]> embed(List<String> texts) {
        return embed(texts, properties.getRetryMaxAttempts(), SPEND_METER);
    }

    private List<float[]> embed(List<String> texts, int rateLimitRetries, String spendMeter) {
        if (!properties.isUsable() || texts == null || texts.isEmpty()) {
            return List.of();
        }
        List<float[]> vectors = new ArrayList<>(texts.size());
        int batchSize = Math.max(1, properties.getBatchSize());
        for (int start = 0; start < texts.size(); start += batchSize) {
            // Pace consecutive batches: the Gemini free tier caps embedding tokens per
            // minute, and firing the corpus batches back-to-back 429'd everything after
            // the first (prod 2026-06-11). Interruption stops the refresh but keeps the
            // prefix embedded so far.
            if (start > 0 && !sleep(properties.getBatchIntervalMs())) {
                return vectors;
            }
            // Enforce the global daily/monthly spend ceiling per
            // batch (each batch is one billable Gemini /embeddings call). A denial here
            // reuses the exact same "return the successfully embedded prefix so far"
            // degradation path already used for a failed/rate-limited batch below —
            // no new error surface, and embedQuery() (a single-batch embed()) naturally
            // returns float[0], which the caller already treats as "fall back to
            // lexical search" (AcademicPolicyService.search).
            if (!spendBreaker.tryAcquire(spendMeter)) {
                log.warn("academic-embedding: global spend ceiling reached at offset {}/{}; "
                        + "returning {} embedded so far", start, texts.size(), vectors.size());
                return vectors;
            }
            List<String> batch = texts.subList(start, Math.min(texts.size(), start + batchSize));
            EmbeddingResponse response = embedBatchWithRetry(batch, rateLimitRetries);
            if (response == null || response.data() == null || response.data().size() != batch.size()) {
                log.warn("academic-embedding: batch failed at offset {}/{}; returning {} embedded so far",
                        start, texts.size(), vectors.size());
                return vectors;
            }
            // Increment ONLY after a successful, fully-decoded batch response — a failed
            // or rate-limited batch (handled above/in embedBatchWithRetry) must not
            // consume spend budget.
            spendBreaker.recordUsage(spendMeter);
            for (EmbeddingResponse.Item item : response.data()) {
                vectors.add(normalizeAndTruncate(item.embedding(), properties.getDimensions()));
            }
        }
        return vectors;
    }

    /** Retries 429s with exponential backoff; any other failure gives up at once. */
    private EmbeddingResponse embedBatchWithRetry(List<String> batch, int rateLimitRetries) {
        long backoffMs = Math.max(1, properties.getRetryBackoffMs());
        for (int attempt = 0; ; attempt++) {
            try {
                return callEmbeddings(batch);
            } catch (RuntimeException exception) {
                // Catch wider than RestClientException: invalid header values (e.g. a
                // credential with a stray newline) surface as IllegalArgumentException
                // from the HTTP client and must degrade, not propagate. Log only the
                // exception class — messages can echo header contents (the secret).
                if (!isRateLimited(exception) || attempt >= rateLimitRetries) {
                    log.warn("academic-embedding: request failed ({}); falling back to lexical. {}",
                            exception.getClass().getSimpleName(), diagnostic(exception));
                    return null;
                }
                log.info("academic-embedding: rate limited; retrying in {}ms (attempt {}/{})",
                        backoffMs, attempt + 1, rateLimitRetries);
                if (!sleep(backoffMs)) {
                    return null;
                }
                backoffMs *= 2;
            }
        }
    }

    // Visible for tests: overriding this simulates upstream behaviour without HTTP.
    EmbeddingResponse callEmbeddings(List<String> batch) {
        return restClient.post()
                .uri("/embeddings")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .headers(headers -> headers.setBearerAuth(properties.getApiKey()))
                .body(new EmbeddingRequest(properties.getModel(), batch, properties.getDimensions()))
                .retrieve()
                .body(EmbeddingResponse.class);
    }

    private static boolean isRateLimited(RuntimeException exception) {
        return exception instanceof RestClientResponseException response
                && response.getStatusCode().value() == 429;
    }

    /**
     * Safe diagnostic for a failed embedding call. For an HTTP error
     * ({@link RestClientResponseException}) it includes the upstream status + response body — e.g.
     * a 429 quota message — which is exactly what makes a dormant-embedding root cause visible
     * (the previous class-name-only log hid that the corpus was failing on quota). The API key
     * lives only in the REQUEST header, never in the response, so this never leaks it.
     */
    private static String diagnostic(RuntimeException exception) {
        if (exception instanceof RestClientResponseException response) {
            String body = response.getResponseBodyAsString();
            if (body.length() > 500) {
                body = body.substring(0, 500) + "…";
            }
            return "status=" + response.getStatusCode().value() + " body=" + body;
        }
        // For non-HTTP failures (e.g. a malformed credential → IllegalArgumentException) the
        // exception message can echo request header contents (the API key), so we omit it and
        // report only the type.
        return "(no HTTP response body)";
    }

    /** Interruptible sleep; false = interrupted, caller abandons the refresh. */
    private static boolean sleep(long millis) {
        if (millis <= 0) {
            return true;
        }
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static float[] normalizeAndTruncate(List<Double> raw, int dimensions) {
        if (raw == null || raw.isEmpty()) {
            return new float[0];
        }
        int size = Math.min(dimensions, raw.size());
        float[] vector = new float[size];
        double sumSquares = 0.0;
        for (int i = 0; i < size; i++) {
            float value = raw.get(i).floatValue();
            vector[i] = value;
            sumSquares += (double) value * value;
        }
        double norm = Math.sqrt(sumSquares);
        if (norm > 0) {
            for (int i = 0; i < size; i++) {
                vector[i] = (float) (vector[i] / norm);
            }
        }
        return vector;
    }

    private static String trimTrailingSlash(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    record EmbeddingRequest(String model, List<String> input, int dimensions) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record EmbeddingResponse(List<Item> data) {

        // Only the embedding vector is consumed. The per-item "index" is intentionally
        // absent: Gemini's OpenAI-compatible endpoint OMITS "index" for the first item
        // (index 0) of every response, so a primitive `int index` made Jackson 3 throw
        // MismatchedInputException ("Cannot map null into type int") and the whole 200
        // response was discarded — embeddings never decoded in prod (2026-06-29). Vectors
        // are matched to inputs by list position, which the endpoint preserves, so the
        // index field is not needed anyway.
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Item(List<Double> embedding) {
        }
    }
}
