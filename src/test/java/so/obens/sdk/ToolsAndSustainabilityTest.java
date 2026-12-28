package so.obens.sdk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** The production tools, workers, social fund and living wage, against a fake of the platform's integration api. */
class ToolsAndSustainabilityTest {
    record Call(String method, String url, String workspace, Map<String, Object> body) {
    }

    private final ObjectMapper json = new ObjectMapper();
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private ObensClient client;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                var raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, Object> body = raw.isBlank() ? null : json.readValue(raw, Map.class);
                var path = exchange.getRequestURI().getRawPath();
                // the sdk calls <host>/v2/core/... and <host>/v2/sustainability/...; routes are what follows the prefix
                var route = path.replaceFirst("^/v2/(core|sustainability)", "");
                calls.add(new Call(exchange.getRequestMethod(), path, exchange.getRequestHeaders().getFirst("X-WORKSPACE-ID"), body));
                Object out;
                if (route.equals("/integration/whoami"))
                    out = Map.of("keyId", "k", "keyName", "n", "accountId", "a", "workspaceId", "ws-1");
                else if (exchange.getRequestMethod().equals("PUT"))
                    out = Map.of("externalId", URLDecoder.decode(route.substring(route.lastIndexOf('/') + 1), StandardCharsets.UTF_8), "id", "id-1", "outcome", "CREATED");
                else if (route.endsWith("/bulk")) {
                    var results = new ArrayList<Map<String, Object>>();
                    for (var item : (List<Map<String, Object>>) body.get("items"))
                        results.add(Map.of("externalId", item.get("externalId"), "id", "id", "outcome", "CREATED"));
                    out = results;
                } else if (route.contains("/files/"))
                    out = Map.of("attachmentId", "att", "uploadUrl", "https://cdn/up", "downloadUrl", "https://cdn/down");
                else {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                var bytes = json.writeValueAsBytes(out);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        server.start();
        client = ObensClient.builder("http://127.0.0.1:" + server.getAddress().getPort() + "/v2/core", "obk_good").build();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void theProductionToolsUseTheCoreApiWithTheFlatPushAsTheBody() {
        var resources = Map.of("machines", client.machines(), "containers", client.containers(), "people", client.people(),
                "tools", client.tools(), "transport", client.transport());
        resources.forEach((path, resource) -> {
            var result = resource.upsert(Map.of("externalId", "x 1", "name", "N"));
            assertEquals(SyncResult.Outcome.CREATED, result.outcome());
            var call = calls.get(calls.size() - 1);
            assertEquals("/v2/core/integration/" + path + "/x%201", call.url());
            assertEquals(Map.of("externalId", "x 1", "name", "N"), call.body());
        });
        var slot = client.containers().fileSlot("ibc 7", "technical-file");
        assertEquals("https://cdn/up", slot.get("uploadUrl"));
        assertEquals("/v2/core/integration/containers/ibc%207/files/technical-file", calls.get(calls.size() - 1).url());
    }

    @Test
    void sustainabilityGoesToItsApiWithTheWorkspaceIdAndNestsBulkItems() {
        client.workers().upsert(Map.of("externalId", "w-1", "fullName", "Amina", "memberNumber", "12"));
        var call = calls.get(calls.size() - 1);
        assertEquals("PUT", call.method());
        assertEquals("/v2/sustainability/integration/workers/w-1", call.url());
        assertEquals("ws-1", call.workspace());
        assertEquals(Map.of("fullName", "Amina", "memberNumber", "12"), call.body()); // the id is in the path

        var results = client.socialFundDocuments().bulk(List.of(
                Map.of("externalId", "d-1", "amount", 10, "type", "DEPOSIT"), Map.of("externalId", "d-2", "amount", 5, "type", "WITHDRAWAL")));
        assertEquals(2, results.size());
        call = calls.get(calls.size() - 1);
        assertEquals("/v2/sustainability/integration/social-fund/documents/bulk", call.url());
        assertEquals(Map.of("items", List.of(
                Map.of("externalId", "d-1", "document", Map.of("amount", 10, "type", "DEPOSIT")),
                Map.of("externalId", "d-2", "document", Map.of("amount", 5, "type", "WITHDRAWAL")))), call.body());

        client.revenues().bulk(List.of(Map.of("externalId", "r-1", "memberNumber", "12", "year", 2026, "month", 3, "values", Map.of("amount", 100))));
        call = calls.get(calls.size() - 1);
        assertEquals("/v2/sustainability/integration/living-wage/revenues/bulk", call.url());
        assertThrows(IllegalStateException.class, () -> client.workers().fileSlot("w-1", "image"));
        assertThrows(IllegalArgumentException.class, () -> client.workers().upsert(Map.of("fullName", "no id")));
    }

    @Test
    void syncersExistForEveryKindAndOnlyFarmersAndFacilitiesCanBeRemoved() {
        for (var kind : Syncer.Kind.values())
            assertNotNull(client.<Map<String, Object>>syncer(kind, r -> Map.of("externalId", r.get("id"))), kind.name());
        var machines = client.<Map<String, Object>>syncer(Syncer.Kind.MACHINES, r -> Map.of("externalId", r.get("id"), "name", r.get("title")));
        var report = machines.init(List.<Map<String, Object>>of(Map.of("id", "m1", "title", "Press"), Map.of("id", "m2", "title", "Mill")));
        assertEquals(2, report.created());
        assertThrows(UnsupportedOperationException.class, () -> machines.remove(Map.of("id", "m1", "title", "Press")));
        var workers = client.<Map<String, Object>>syncer(Syncer.Kind.WORKERS, r -> Map.of("externalId", r.get("id"), "fullName", r.get("name")));
        assertEquals(SyncResult.Outcome.CREATED, workers.push(Map.of("id", "w1", "name", "A")).outcome());
        assertThrows(UnsupportedOperationException.class, () -> workers.remove(Map.of("id", "w1", "name", "A")));
    }
}
