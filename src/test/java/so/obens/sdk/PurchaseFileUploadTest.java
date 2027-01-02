package so.obens.sdk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PurchaseFileUploadTest {
    private final ObjectMapper json = new ObjectMapper();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> puts = new CopyOnWriteArrayList<>();
    private final List<String> uploaded = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String url;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        url = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", exchange -> {
            var raw = exchange.getRequestBody().readAllBytes();
            var path = exchange.getRequestURI().getRawPath();
            var query = exchange.getRequestURI().getRawQuery();
            calls.add(exchange.getRequestMethod() + " " + path + (query == null ? "" : "?" + query));
            Object out = null;
            if (path.equals("/integration/whoami"))
                out = Map.of("accountId", "acc", "workspaceId", "ws");
            else if (path.startsWith("/upload/")) {
                uploaded.add(new String(raw, StandardCharsets.UTF_8));
                out = Map.of("statusCode", 200, "size", 8, "secureUrl", "https://cdn.test/f1", "mimeType", "application/pdf");
            } else if (path.contains("/files/"))
                out = Map.of("uploadUrl", url + "/upload/in/dir1?token=t");
            else if (exchange.getRequestMethod().equals("PUT")) {
                puts.add(json.readValue(raw, Map.class));
                out = Map.of("externalId", "p-1", "id", "id-1", "outcome", puts.size() == 1 ? "CREATED" : "UPDATED");
            }
            var bytes = json.writeValueAsBytes(out);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aFileInAPurchasesDataIsUploadedToItsFieldAndWrittenWithASecondPush() {
        var client = ObensClient.builder(url, "obk_good").traceUrl(url).retryDelay(java.time.Duration.ofMillis(1)).build();
        var push = new LinkedHashMap<String, Object>();
        push.put("externalId", "p-1");
        push.put("elementId", "el");
        push.put("subActorId", "farmer-id");
        push.put("collected", new LinkedHashMap<>(Map.of("name", "Lot", "data", new LinkedHashMap<>(Map.of(
                "Year", "2024", "Receipt", FileSource.of("receipt.pdf", "PDFBYTES".getBytes()))))));

        var result = client.transactions().upsert(push);

        assertEquals("CREATED", result.outcome().name());
        // the first push has no file, the slot is asked for the field of the purchase's batch, the bytes go to the field's own address
        assertEquals(Map.of("Year", "2024"), ((Map<String, Object>) puts.get(0).get("collected")).get("data"));
        assertTrue(calls.contains("POST /integration/batches/p-1/files/Receipt?owner-id=farmer-id"));
        assertTrue(uploaded.get(0).contains("PDFBYTES"));
        // the second push writes the stored file into the field
        var link = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) puts.get(1).get("collected")).get("data")).get("Receipt");
        assertEquals("https://cdn.test/f1", link.get("downloadUrl"));
        assertEquals("receipt.pdf", link.get("name"));
        assertEquals("application/pdf", link.get("type"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aSyncerOfPurchasesMapsEachRecordAndPushesItWithItsFiles() {
        var client = ObensClient.builder(url, "obk_good").traceUrl(url).retryDelay(java.time.Duration.ofMillis(1)).build();
        var mapper = Mapper.<String>builder()
                .field("externalId", id -> id)
                .constant("elementId", "el")
                .constant("subActorId", "farmer-id")
                .constant("collected.name", "Lot")
                .field("collected.data.Receipt", id -> FileSource.of("receipt.pdf", "PDFBYTES".getBytes()))
                .build();

        var report = client.syncer(Syncer.Kind.TRANSACTIONS, mapper).init(List.of("p-1"));

        assertEquals(1, report.created());
        assertEquals(2, puts.size());
        assertTrue(uploaded.get(0).contains("PDFBYTES"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aFileInABatchsDataIsUploadedToItsFieldAndWrittenWithASecondPush() {
        var client = ObensClient.builder(url, "obk_good").traceUrl(url).retryDelay(java.time.Duration.ofMillis(1)).build();
        var push = new LinkedHashMap<String, Object>();
        push.put("externalId", "b-1");
        push.put("elementId", "el");
        push.put("name", "Lot");
        push.put("data", new LinkedHashMap<>(Map.of("Year", "2024", "Receipt", FileSource.of("receipt.pdf", "PDFBYTES".getBytes()))));

        client.batches().upsert(push);

        assertEquals(Map.of("Year", "2024"), puts.get(0).get("data"));
        assertTrue(calls.contains("POST /integration/batches/b-1/files/Receipt"));
        assertTrue(uploaded.get(0).contains("PDFBYTES"));
        var link = (Map<String, Object>) ((Map<String, Object>) puts.get(1).get("data")).get("Receipt");
        assertEquals("https://cdn.test/f1", link.get("downloadUrl"));
        assertEquals("receipt.pdf", link.get("name"));
    }
}
