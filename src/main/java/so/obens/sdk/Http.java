package so.obens.sdk;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** HttpClient wrapper: api key header, JSON, timeout, and retries with backoff on transient failures. */
final class Http {
    private static final Set<Integer> RETRYABLE = Set.of(408, 425, 429, 500, 502, 503, 504);

    final ObjectMapper json = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final HttpClient client;
    private final String baseUrl;
    private final String apiKey;
    private final Duration timeout;
    private final int maxRetries;
    private final Duration retryDelay;
    private final String accountId;
    // headers that need a lookup first (the workspace id), asked once per request
    private final Supplier<Map<String, String>> extraHeaders;

    Http(String baseUrl, String apiKey, Duration timeout, int maxRetries, Duration retryDelay, String accountId) {
        this(baseUrl, apiKey, timeout, maxRetries, retryDelay, accountId, null);
    }

    Http(String baseUrl, String apiKey, Duration timeout, int maxRetries, Duration retryDelay, String accountId,
         Supplier<Map<String, String>> extraHeaders) {
        if (baseUrl == null || baseUrl.isBlank()) throw new IllegalArgumentException("baseUrl is required");
        if (apiKey == null || apiKey.isBlank()) throw new IllegalArgumentException("apiKey is required");
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.apiKey = apiKey;
        this.timeout = timeout;
        this.maxRetries = maxRetries;
        this.retryDelay = retryDelay;
        this.accountId = accountId;
        this.extraHeaders = extraHeaders;
        this.client = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    <T> T request(String method, String requestPath, Object body, TypeReference<T> type) {
        // a delegated account to act on, instead of the key's own
        var path = accountId == null ? requestPath
                : requestPath + (requestPath.contains("?") ? "&" : "?") + "account-id=" + Resource.encode(accountId);
        try {
            var extra = extraHeaders == null ? Map.<String, String>of() : extraHeaders.get();
            var payload = body == null ? null : json.writeValueAsString(body);
            for (int attempt = 0; ; attempt++) {
                var builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                        .timeout(timeout)
                        .header("X-API-KEY", apiKey)
                        .header("Accept", "application/json");
                extra.forEach(builder::header);
                if (payload != null) builder.header("Content-Type", "application/json");
                builder.method(method, payload == null
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(payload));

                HttpResponse<String> response;
                try {
                    response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
                } catch (IOException e) {
                    // network error or timeout: safe to repeat because every call is an upsert
                    if (attempt >= maxRetries) throw e;
                    sleep(delay(attempt, null));
                    continue;
                }
                var status = response.statusCode();
                if (status >= 200 && status < 300) {
                    var text = response.body();
                    return text == null || text.isBlank() ? null : json.readValue(text, type);
                }
                if (RETRYABLE.contains(status) && attempt < maxRetries) {
                    sleep(delay(attempt, response.headers().firstValue("Retry-After").orElse(null)));
                    continue;
                }
                throw new ObensApiException(status, response.body(), method, path);
            }
        } catch (IOException e) {
            throw new ObensException("Request failed: " + method + " " + path, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ObensException("Interrupted: " + method + " " + path, e);
        }
    }

    /**
     * Sends bytes to an upload address the platform handed out (multipart, part {@code file}). The address is the file
     * storage's own and signed, so no api key goes with it. Returns the storage's answer (the stored file, as json).
     */
    String upload(String uploadUrl, String fileName, byte[] bytes) {
        var boundary = "obens-" + java.util.UUID.randomUUID();
        var head = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + fileName.replace("\"", "") + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        var tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        var body = new byte[head.length + bytes.length + tail.length];
        System.arraycopy(head, 0, body, 0, head.length);
        System.arraycopy(bytes, 0, body, head.length, bytes.length);
        System.arraycopy(tail, 0, body, head.length + bytes.length, tail.length);
        try {
            for (int attempt = 0; ; attempt++) {
                var request = HttpRequest.newBuilder(URI.create(uploadUrl)).timeout(timeout)
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
                HttpResponse<String> response;
                try {
                    response = client.send(request, HttpResponse.BodyHandlers.ofString());
                } catch (IOException e) {
                    if (attempt >= maxRetries) throw e;
                    sleep(delay(attempt, null));
                    continue;
                }
                var status = response.statusCode();
                if (status >= 200 && status < 300) return response.body();
                if (RETRYABLE.contains(status) && attempt < maxRetries) {
                    sleep(delay(attempt, null));
                    continue;
                }
                throw new ObensApiException(status, response.body(), "POST", "upload " + fileName);
            }
        } catch (IOException e) {
            throw new ObensException("Upload failed: " + fileName, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ObensException("Interrupted: upload " + fileName, e);
        }
    }

    private Duration delay(int attempt, String retryAfter) {
        try {
            if (retryAfter != null && Double.parseDouble(retryAfter) > 0)
                return Duration.ofMillis((long) (Double.parseDouble(retryAfter) * 1000));
        } catch (NumberFormatException ignored) {
            // fall back to the backoff
        }
        return retryDelay.multipliedBy(1L << attempt);
    }

    private static void sleep(Duration duration) throws InterruptedException {
        Thread.sleep(duration.toMillis());
    }
}
