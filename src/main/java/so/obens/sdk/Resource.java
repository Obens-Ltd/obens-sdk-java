package so.obens.sdk;

import com.fasterxml.jackson.core.type.TypeReference;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * One kind of record: farmers, facilities, the production tools, workers, social fund documents or living wage
 * revenues. A push is a map: build it with a {@link Mapper} or by hand. For the sustainability kinds (workers, social
 * fund, living wage) you push the same flat map; the platform's bulk format nests the fields, which is done here.
 */
public final class Resource implements Syncer.Pusher {
    public static final int MAX_BULK = 500;

    private final Http http;
    private final String path;
    // set for the sustainability kinds: the name the fields are nested under in a bulk item
    private final String bodyField;

    Resource(Http http, String path) {
        this(http, path, null);
    }

    Resource(Http http, String path, String bodyField) {
        this.http = http;
        this.path = path;
        this.bodyField = bodyField;
    }

    /**
     * Creates the record the first time {@code externalId} is seen, updates it afterwards. Safe to repeat. A farmer's
     * {@code data} may hold files ({@link FileSource}, or a list of them) next to plain links: the farmer is pushed first,
     * then each file is uploaded to the place the platform hands out, then the links are written into the fields.
     */
    public SyncResult upsert(Map<String, Object> push) {
        var externalId = push.get("externalId");
        if (externalId == null || externalId.toString().isBlank())
            throw new IllegalArgumentException("externalId is required");
        var files = fileFields(push);
        if (files.isEmpty()) return put(push);
        var plain = new java.util.LinkedHashMap<>(push);
        var plainData = new java.util.LinkedHashMap<>(data(push));
        files.keySet().forEach(plainData::remove);
        if (plainData.isEmpty()) plain.remove("data"); else plain.put("data", plainData);
        var first = put(plain);
        var links = new java.util.LinkedHashMap<String, Object>();
        files.forEach((field, value) -> links.put(field, upload(externalId.toString(), field, value)));
        var second = put(Map.of("externalId", externalId.toString(), "data", links));
        return new SyncResult(first.externalId(), second.id() != null ? second.id() : first.id(), first.outcome(), null);
    }

    private boolean takesFiles() {
        return bodyField == null && path.endsWith("/sub-actors");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(Map<String, Object> push) {
        return push.get("data") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static boolean isFile(Object value) {
        return value instanceof FileSource
                || (value instanceof java.util.Collection<?> list && list.stream().anyMatch(FileSource.class::isInstance));
    }

    /** The fields of {@code data} that hold a file to upload, in order. */
    private Map<String, Object> fileFields(Map<String, Object> push) {
        var out = new java.util.LinkedHashMap<String, Object>();
        if (takesFiles()) data(push).forEach((field, value) -> {
            if (isFile(value)) out.put(field, value);
        });
        return out;
    }

    /** Uploads what is a file in {@code value} (one, or a list mixing files and links) and returns it as links. */
    private Object upload(String externalId, String field, Object value) {
        if (value instanceof FileSource file) return uploaded(externalId, field, file);
        var out = new ArrayList<Object>();
        for (var item : (java.util.Collection<?>) value)
            out.add(item instanceof FileSource file ? uploaded(externalId, field, file) : item);
        return out;
    }

    private Map<String, Object> uploaded(String externalId, String field, FileSource file) {
        Map<String, Object> slot = http.request("POST", path + "/" + encode(externalId) + "/files/" + encode(field)
                + "?name=" + encode(file.name()), null, new TypeReference<>() {
        });
        http.upload(slot.get("uploadUrl").toString(), file.name(), file.bytes());
        return Map.of("url", slot.get("downloadUrl"), "name", file.name());
    }

    private SyncResult put(Map<String, Object> push) {
        var externalId = push.get("externalId");
        Map<String, Object> body = push;
        if (bodyField != null) {
            body = new java.util.LinkedHashMap<>(push);
            body.remove("externalId"); // the id is in the path
        }
        return http.request("PUT", path + "/" + encode(externalId.toString()), body, new TypeReference<>() {
        });
    }

    /** Upserts many in requests of at most 500. One result per item, in order, failures included. */
    public List<SyncResult> bulk(List<Map<String, Object>> items) {
        return bulk(items, MAX_BULK);
    }

    @Override
    public List<SyncResult> bulk(List<Map<String, Object>> items, int chunkSize) {
        var size = Math.min(chunkSize, MAX_BULK);
        var results = new ArrayList<SyncResult>();
        if (takesFiles() && items.stream().anyMatch(i -> !fileFields(i).isEmpty())) {
            // a farmer with files needs the upload steps, so it goes one by one; the others still go in bulk, all in order
            var run = new ArrayList<Map<String, Object>>();
            for (var item : items) {
                if (fileFields(item).isEmpty()) {
                    run.add(item);
                    continue;
                }
                if (!run.isEmpty()) {
                    results.addAll(bulk(run, chunkSize));
                    run.clear();
                }
                try {
                    results.add(upsert(item));
                } catch (ObensApiException | ObensException e) {
                    results.add(new SyncResult(String.valueOf(item.get("externalId")), null, SyncResult.Outcome.FAILED, e.getMessage()));
                }
            }
            if (!run.isEmpty()) results.addAll(bulk(run, chunkSize));
            return results;
        }
        for (int i = 0; i < items.size(); i += size) {
            var slice = items.subList(i, Math.min(i + size, items.size()));
            List<Map<String, Object>> sent = bodyField == null ? slice : slice.stream().map(this::nested).toList();
            List<SyncResult> part = http.request("POST", path + "/bulk", Map.of("items", sent), new TypeReference<>() {
            });
            results.addAll(part);
        }
        return results;
    }

    private Map<String, Object> nested(Map<String, Object> item) {
        var body = new java.util.LinkedHashMap<>(item);
        var externalId = body.remove("externalId");
        var out = new java.util.LinkedHashMap<String, Object>();
        out.put("externalId", externalId);
        out.put(bodyField, body);
        return out;
    }

    /**
     * Where to upload a file of a record that has files (a machine's {@code image}; a container's {@code image},
     * {@code technical-file}, {@code certificate}, {@code migration-test}; a tool's {@code image}, {@code technical-file},
     * {@code certificate}): {@code attachmentId}, {@code uploadUrl}, {@code downloadUrl}. POST the file (multipart,
     * part {@code file}) to {@code uploadUrl}. For a file that already lives at an address, set the record's
     * {@code imageUrl} (and the like) in the push instead.
     */
    public Map<String, Object> fileSlot(String externalId, String slot) {
        if (bodyField != null) throw new IllegalStateException("this kind has no files");
        return http.request("POST", path + "/" + encode(externalId) + "/files/" + encode(slot), null, new TypeReference<>() {
        });
    }

    public Map<String, Object> get(String externalId) {
        return get(externalId, null);
    }

    /** {@code subActor}: the external id of the farmer a facility belongs to (facility ids are unique per owner). */
    public Map<String, Object> get(String externalId, String subActor) {
        var query = subActor == null || subActor.isBlank() ? "" : "?sub-actor=" + encode(subActor);
        return http.request("GET", path + "/" + encode(externalId) + query, null, new TypeReference<>() {
        });
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
