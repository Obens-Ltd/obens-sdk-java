package so.obens.sdk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class FileUploadTest {
    private final ObjectMapper json = new ObjectMapper();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> puts = new CopyOnWriteArrayList<>();
    private final Map<String, String> uploaded = new LinkedHashMap<>();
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
            var method = exchange.getRequestMethod();
            calls.add(method + " " + path + (query == null ? "" : "?" + query));
            int status = 200;
            Object out = null;
            if (path.startsWith("/upload/")) {
                // the file storage: no api key, multipart with the bytes
                assertNull(exchange.getRequestHeaders().getFirst("X-API-KEY"));
                uploaded.put(path, new String(raw, StandardCharsets.UTF_8));
                out = Map.of("ok", true);
            } else if (method.equals("POST") && path.contains("/files/")) {
                if (path.endsWith("/Broken")) status = 400;
                else out = Map.of("attachmentId", "a1", "uploadUrl", url + "/upload" + path.substring(path.indexOf("/files")),
                        "downloadUrl", "https://cdn.test" + path.substring(path.indexOf("/files")) + "/file");
            } else if (method.equals("PUT")) {
                var body = (Map<String, Object>) json.readValue(raw, Map.class);
                puts.add(body);
                out = Map.of("externalId", path.substring(path.lastIndexOf('/') + 1), "id", "id-1", "outcome", puts.size() == 1 ? "CREATED" : "UPDATED");
            } else if (method.equals("POST") && path.equals("/integration/sub-actors/bulk")) {
                var results = new ArrayList<Map<String, Object>>();
                for (var item : (List<Map<String, Object>>) ((Map<String, Object>) json.readValue(raw, Map.class)).get("items"))
                    results.add(Map.of("externalId", item.get("externalId"), "id", "b", "outcome", "CREATED"));
                out = results;
            }
            var bytes = out == null ? new byte[0] : json.writeValueAsBytes(out);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private Resource farmers() {
        return ObensClient.builder(url, "obk_good").retryDelay(java.time.Duration.ofMillis(1)).build().subActors();
    }

    @Test
    @SuppressWarnings("unchecked")
    void aFileInADataFieldIsUploadedAndItsLinkWrittenAfterTheFarmer() throws IOException {
        var sheet = Files.createTempFile("sheet", ".pdf");
        Files.writeString(sheet, "PDFBYTES");
        var push = new LinkedHashMap<String, Object>();
        push.put("externalId", "farmer-42");
        push.put("name", "Amina");
        push.put("data", new LinkedHashMap<>(Map.of(
                "Crop", "Coffee",
                "Certificate", "https://files.example.com/c.pdf",
                "Sheet", FileSource.of(sheet),
                "Photos", List.of(FileSource.of("a.jpg", "AAA".getBytes()), "https://x.test/b.jpg"))));

        var result = farmers().upsert(push);

        assertEquals("CREATED", result.outcome().name());
        // first the farmer without the files (links stay), then the file fields as links
        var first = (Map<String, Object>) puts.get(0).get("data");
        assertEquals(Map.of("Crop", "Coffee", "Certificate", "https://files.example.com/c.pdf"), first);
        var second = (Map<String, Object>) puts.get(1).get("data");
        var sheetLink = (Map<String, Object>) second.get("Sheet");
        assertEquals("https://cdn.test/files/Sheet/file", sheetLink.get("url"));
        assertEquals(sheet.getFileName().toString(), sheetLink.get("name"));
        var photos = (List<Object>) second.get("Photos");
        assertEquals("a.jpg", ((Map<String, Object>) photos.get(0)).get("name"));
        assertEquals("https://x.test/b.jpg", photos.get(1));
        // the bytes went to the slot's address
        assertTrue(uploaded.get("/upload/files/Sheet").contains("PDFBYTES"));
        assertTrue(uploaded.get("/upload/files/Photos").contains("AAA"));
        assertTrue(calls.contains("POST /integration/sub-actors/farmer-42/files/Sheet?name=" + Resource.encode(sheet.getFileName().toString())));
    }

    @Test
    void aPushWithoutFilesIsOneRequestAsBefore() {
        farmers().upsert(new LinkedHashMap<>(Map.of("externalId", "f", "name", "N", "data", Map.of("Certificate", "https://x.test/c.pdf"))));
        assertEquals(List.of("PUT /integration/sub-actors/f"), calls);
    }

    @Test
    void inABulkFarmersWithFilesGoOneByOneAndTheRestInBulkAllInOrder() {
        var withFile = new LinkedHashMap<String, Object>(Map.of("externalId", "b", "name", "B",
                "data", Map.of("Sheet", FileSource.of("s.pdf", "X".getBytes()))));
        var results = farmers().bulk(List.of(
                Map.of("externalId", "a", "name", "A"), withFile, Map.of("externalId", "c", "name", "C")));
        assertEquals(List.of("a", "b", "c"), results.stream().map(SyncResult::externalId).toList());
        assertEquals(2, calls.stream().filter(c -> c.equals("POST /integration/sub-actors/bulk")).count());
    }

    @Test
    void aFileThatFailsToUploadFailsOnlyItsOwnItemInABulk() {
        var broken = new LinkedHashMap<String, Object>(Map.of("externalId", "x", "name", "X",
                "data", Map.of("Broken", FileSource.of("s.pdf", "X".getBytes()))));
        var results = farmers().bulk(List.of(broken, Map.of("externalId", "y", "name", "Y")));
        assertEquals(SyncResult.Outcome.FAILED, results.get(0).outcome());
        assertEquals(SyncResult.Outcome.CREATED, results.get(1).outcome());
    }
}
