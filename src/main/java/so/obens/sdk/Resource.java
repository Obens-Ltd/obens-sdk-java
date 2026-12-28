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
public final class Resource {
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

    /** Creates the record the first time {@code externalId} is seen, updates it afterwards. Safe to repeat. */
    public SyncResult upsert(Map<String, Object> push) {
        var externalId = push.get("externalId");
        if (externalId == null || externalId.toString().isBlank())
            throw new IllegalArgumentException("externalId is required");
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

    public List<SyncResult> bulk(List<Map<String, Object>> items, int chunkSize) {
        var size = Math.min(chunkSize, MAX_BULK);
        var results = new ArrayList<SyncResult>();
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
