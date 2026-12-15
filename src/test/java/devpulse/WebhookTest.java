package devpulse;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = {"devpulse.webhook-secret=test-secret", "devpulse.dashboard-password=test-password-123"})
@AutoConfigureMockMvc
@Testcontainers
class WebhookTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    static final String BEFORE = "a".repeat(40);
    static final String AFTER = "b".repeat(40);
    static final String MISSING = "c".repeat(40);
    static final String ZERO = "0".repeat(40);

    static final String COMPARE_JSON = """
        {"files":[{"filename":"src/app.js","status":"modified","additions":2,"deletions":1,
                   "patch":"@@ -1 +1,2 @@\\n-old\\n+new\\n+more"}]}""";
    static final String COMMIT_JSON = """
        {"files":[{"filename":"README.md","status":"added","additions":1,"deletions":0,
                   "patch":"@@ -0,0 +1 @@\\n+hello"}]}""";

    // A tiny local stand-in for api.github.com, so tests never touch the network.
    static final AtomicInteger githubCalls = new AtomicInteger();
    static final HttpServer github = startGithubStub();

    static HttpServer startGithubStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> {
                githubCalls.incrementAndGet();
                String path = ex.getRequestURI().getPath();
                String json = path.equals("/repos/acme/app/compare/" + BEFORE + "..." + AFTER) ? COMPARE_JSON
                        : path.equals("/repos/acme/app/commits/" + AFTER) ? COMMIT_JSON : null;
                try (ex) {
                    if (json == null) {
                        ex.sendResponseHeaders(404, -1);
                    } else {
                        byte[] bytes = json.getBytes(UTF_8);
                        ex.getResponseHeaders().add("Content-Type", "application/json");
                        ex.sendResponseHeaders(200, bytes.length);
                        ex.getResponseBody().write(bytes);
                    }
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void githubStubUrl(DynamicPropertyRegistry registry) {
        registry.add("devpulse.github-api-url", () -> "http://127.0.0.1:" + github.getAddress().getPort());
    }

    static String pushWithShas(String before, String after) {
        return """
            {"ref":"refs/heads/feature-x","before":"%s","after":"%s","repository":{"full_name":"acme/app"},
             "sender":{"login":"alice"},"commits":[{"added":[],"modified":["src/app.js"],"removed":[]}]}"""
                .formatted(before, after);
    }

    static final String PUSH = """
        {"ref":"refs/heads/feature-x","repository":{"full_name":"acme/app"},"sender":{"login":"alice"},
         "commits":[{"added":["a.txt"],"modified":["b.txt"],"removed":[]},
                    {"added":[],"modified":["b.txt"],"removed":["c.txt"]}]}""";

    static final String PASSWORD = "test-password-123";

    @Autowired MockMvc mvc;
    MockHttpSession session; // a signed-in session, created before each test
    @Autowired JdbcClient jdbc;

    @BeforeEach
    void reset() throws Exception {
        session = login();
        jdbc.sql("DELETE FROM events").update();
        jdbc.sql("DELETE FROM diff_cache").update();
        githubCalls.set(0);
    }

    @Test
    void signedPushIsStoredOnce() throws Exception {
        send("push", "d1", sign(PUSH), PUSH).andExpect(status().isCreated());

        assertEquals(1L, count());
        assertEquals("acme/app feature-x alice",
                jdbc.sql("SELECT repo || ' ' || branch || ' ' || author FROM events WHERE delivery_id = 'd1'")
                        .query(String.class).single());
        assertEquals(List.of("a.txt", "b.txt", "c.txt"),
                jdbc.sql("SELECT jsonb_array_elements_text(files) FROM events WHERE delivery_id = 'd1'")
                        .query(String.class).list());
    }

    @Test
    void duplicateDeliveryIsStoredOnce() throws Exception {
        send("push", "d1", sign(PUSH), PUSH).andExpect(status().isCreated());
        send("push", "d1", sign(PUSH), PUSH).andExpect(status().isOk());

        assertEquals(1L, count());
    }

    @Test
    void tamperedBodyIsRejected() throws Exception {
        send("push", "d1", sign(PUSH), PUSH.replace("alice", "mallory")).andExpect(status().isUnauthorized());

        assertEquals(0L, count());
    }

    @Test
    void missingSignatureIsRejected() throws Exception {
        send("push", "d1", null, PUSH).andExpect(status().isUnauthorized());

        assertEquals(0L, count());
    }

    @Test
    void pingIsAcceptedButNotStored() throws Exception {
        String ping = "{\"zen\":\"ok\"}";
        send("ping", "d2", sign(ping), ping).andExpect(status().isOk());

        assertEquals(0L, count());
    }

    @Test
    void eventsEndpointReturnsStoredPushes() throws Exception {
        send("push", "d1", sign(PUSH), PUSH).andExpect(status().isCreated());

        mvc.perform(get("/events"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].delivery").value("d1"))
                .andExpect(jsonPath("$[0].repo").value("acme/app"))
                .andExpect(jsonPath("$[0].branch").value("feature-x"))
                .andExpect(jsonPath("$[0].author").value("alice"))
                .andExpect(jsonPath("$[0].files[1]").value("b.txt"));
    }

    @Test
    void newPushIsStreamedToSubscribers() throws Exception {
        MvcResult stream = mvc.perform(get("/events/stream"))
                .andExpect(request().asyncStarted()).andReturn();

        send("push", "d1", sign(PUSH), PUSH).andExpect(status().isCreated());

        String body = stream.getResponse().getContentAsString();
        assertTrue(body.contains("event:push"), body);
        assertTrue(body.contains("\"delivery\":\"d1\""), body);
    }

    @Test
    void duplicateDeliveryIsStreamedOnce() throws Exception {
        MvcResult stream = mvc.perform(get("/events/stream"))
                .andExpect(request().asyncStarted()).andReturn();

        send("push", "d1", sign(PUSH), PUSH).andExpect(status().isCreated());
        send("push", "d1", sign(PUSH), PUSH).andExpect(status().isOk());

        String body = stream.getResponse().getContentAsString();
        assertEquals(1, body.split("\"delivery\":\"d1\"", -1).length - 1, body);
    }

    static String push(String branch, String author, String file) {
        return """
            {"ref":"refs/heads/%s","repository":{"full_name":"acme/app"},"sender":{"login":"%s"},
             "commits":[{"added":[],"modified":["%s"],"removed":[]}]}""".formatted(branch, author, file);
    }

    @Test
    void sharedFileOnAnotherBranchByAnotherAuthorIsFlagged() throws Exception {
        MvcResult stream = mvc.perform(get("/events/stream"))
                .andExpect(request().asyncStarted()).andReturn();

        send("push", "d1", sign(PUSH), PUSH).andExpect(status().isCreated()); // alice on feature-x: a, b, c
        String bob = push("feature-y", "bob", "b.txt");
        send("push", "d2", sign(bob), bob).andExpect(status().isCreated());

        String body = stream.getResponse().getContentAsString();
        int at = body.indexOf("event:overlap");
        assertTrue(at >= 0, body);
        String overlap = body.substring(at);
        assertTrue(overlap.contains("\"otherBranch\":\"feature-x\""), body);
        assertTrue(overlap.contains("\"otherAuthor\":\"alice\""), body);
        assertTrue(overlap.contains("\"files\":[\"b.txt\"]"), body);
    }

    @Test
    void sameAuthorSameBranchOrDisjointFilesAreNotFlagged() throws Exception {
        MvcResult stream = mvc.perform(get("/events/stream"))
                .andExpect(request().asyncStarted()).andReturn();

        send("push", "d1", sign(PUSH), PUSH).andExpect(status().isCreated()); // alice on feature-x: a, b, c
        // Each case uses its own file so earlier pushes can't trigger a legitimate overlap in a later one.
        String[][] others = {
                {"d2", "feature-y", "alice", "a.txt"},   // same author as d1
                {"d3", "feature-x", "bob", "c.txt"},     // same branch as d1
                {"d4", "feature-z", "bob", "other.txt"}  // no shared file with anything
        };
        for (String[] o : others) {
            String body = push(o[1], o[2], o[3]);
            send("push", o[0], sign(body), body).andExpect(status().isCreated());
        }

        String streamed = stream.getResponse().getContentAsString();
        assertFalse(streamed.contains("event:overlap"), streamed);
    }

    @Test
    void staleActivityIsIgnored() throws Exception {
        jdbc.sql("INSERT INTO events (delivery_id, repo, branch, author, files, received_at) "
                + "VALUES ('old', 'acme/app', 'feature-x', 'alice', CAST('[\"b.txt\"]' AS jsonb), "
                + "now() - interval '8 days')").update();
        MvcResult stream = mvc.perform(get("/events/stream"))
                .andExpect(request().asyncStarted()).andReturn();

        String bob = push("feature-y", "bob", "b.txt");
        send("push", "d2", sign(bob), bob).andExpect(status().isCreated());

        assertFalse(stream.getResponse().getContentAsString().contains("event:overlap"));
    }

    @Test
    void overlapsEndpointListsCurrentConflicts() throws Exception {
        send("push", "d1", sign(PUSH), PUSH).andExpect(status().isCreated()); // alice on feature-x: a, b, c
        String bob = push("feature-y", "bob", "b.txt");
        send("push", "d2", sign(bob), bob).andExpect(status().isCreated());

        mvc.perform(get("/overlaps"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].repo").value("acme/app"))
                .andExpect(jsonPath("$[0].branch").value("feature-x"))
                .andExpect(jsonPath("$[0].author").value("alice"))
                .andExpect(jsonPath("$[0].otherBranch").value("feature-y"))
                .andExpect(jsonPath("$[0].otherAuthor").value("bob"))
                .andExpect(jsonPath("$[0].files[0]").value("b.txt"));
    }

    @Test
    void overlapsEndpointIsEmptyWithoutConflicts() throws Exception {
        send("push", "d1", sign(PUSH), PUSH).andExpect(status().isCreated());

        mvc.perform(get("/overlaps"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void dashboardOriginMayReadTheFeed() throws Exception {
        mvc.perform(get("/events").header("Origin", "http://localhost:3000"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:3000"))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"));
    }

    @Test
    void otherOriginsAreBlocked() throws Exception {
        mvc.perform(get("/events").header("Origin", "http://evil.example"))
                .andExpect(status().isForbidden());
    }

    @Test
    void diffIsFetchedFromGithubThenServedFromCache() throws Exception {
        String body = pushWithShas(BEFORE, AFTER);
        send("push", "d1", sign(body), body).andExpect(status().isCreated());

        mvc.perform(get("/events/d1/diff"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("push"))
                .andExpect(jsonPath("$.files[0].filename").value("src/app.js"))
                .andExpect(jsonPath("$.files[0].additions").value(2))
                .andExpect(jsonPath("$.files[0].patch", containsString("+new")));
        assertEquals(1, githubCalls.get());

        mvc.perform(get("/events/d1/diff")).andExpect(status().isOk());
        assertEquals(1, githubCalls.get(), "second read should come from the cache");
    }

    @Test
    void firstPushToANewBranchShowsTheTipCommit() throws Exception {
        String body = pushWithShas(ZERO, AFTER);
        send("push", "d1", sign(body), body).andExpect(status().isCreated());

        mvc.perform(get("/events/d1/diff"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("commit"))
                .andExpect(jsonPath("$.files[0].filename").value("README.md"));
    }

    @Test
    void diffIsNotFoundWhenGithubDoesNotHaveTheCommits() throws Exception {
        String body = pushWithShas(BEFORE, MISSING);
        send("push", "d1", sign(body), body).andExpect(status().isCreated());

        mvc.perform(get("/events/d1/diff")).andExpect(status().isNotFound());
    }

    @Test
    void diffIsNotFoundForEventsWithoutCommitIds() throws Exception {
        send("push", "d1", sign(PUSH), PUSH).andExpect(status().isCreated());

        mvc.perform(get("/events/d1/diff")).andExpect(status().isNotFound());
        assertEquals(0, githubCalls.get(), "no GitHub call without commit IDs");
    }

    @Test
    void diffIsNotFoundForUnknownDeliveries() throws Exception {
        mvc.perform(get("/events/nope/diff")).andExpect(status().isNotFound());
        assertEquals(0, githubCalls.get());
    }

    @Test
    void eventsReportWhetherADiffIsAvailable() throws Exception {
        send("push", "d1", sign(PUSH), PUSH).andExpect(status().isCreated());
        String withShas = pushWithShas(BEFORE, AFTER);
        send("push", "d2", sign(withShas), withShas).andExpect(status().isCreated());

        mvc.perform(get("/events"))
                .andExpect(jsonPath("$[?(@.delivery=='d1')].diffAvailable").value(false))
                .andExpect(jsonPath("$[?(@.delivery=='d2')].diffAvailable").value(true));
    }

    @Test
    void feedEndpointsRequireLogin() throws Exception {
        for (String path : List.of("/events", "/overlaps", "/events/stream", "/events/d1/diff", "/session")) {
            mvc.perform(MockMvcRequestBuilders.get(path)).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void wrongPasswordIsRejected() throws Exception {
        mvc.perform(post("/login").param("username", "team").param("password", "not-the-password"))
                .andExpect(status().isUnauthorized());
        mvc.perform(MockMvcRequestBuilders.get("/session")).andExpect(status().isUnauthorized());
    }

    @Test
    void signingInUnlocksTheFeedAndSigningOutLocksItAgain() throws Exception {
        mvc.perform(get("/session")).andExpect(status().isNoContent());
        mvc.perform(get("/events")).andExpect(status().isOk());

        mvc.perform(post("/logout").session(session)).andExpect(status().isNoContent());
        mvc.perform(get("/session")).andExpect(status().isUnauthorized());
    }

    @Test
    void shortDashboardPasswordsAreRefused() {
        assertThrows(IllegalStateException.class,
                () -> new SecurityConfig().users("short", new BCryptPasswordEncoder()));
    }

    // The webhook tests above never sign in: GitHub cannot, and the HMAC signature is what protects that endpoint.

    private MockHttpSession login() throws Exception {
        MvcResult result = mvc.perform(post("/login").param("username", "team").param("password", PASSWORD))
                .andExpect(status().isNoContent()).andReturn();
        return (MockHttpSession) result.getRequest().getSession(false);
    }

    /** Shadows the static import so every feed request below is made from the signed-in session. */
    private MockHttpServletRequestBuilder get(String url) {
        return MockMvcRequestBuilders.get(url).session(session);
    }

    private long count() {
        return jdbc.sql("SELECT count(*) FROM events").query(Long.class).single();
    }

    private ResultActions send(String event, String delivery, String signature, String body) throws Exception {
        MockHttpServletRequestBuilder req = post("/webhook")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .header("X-GitHub-Event", event)
                .header("X-GitHub-Delivery", delivery);
        if (signature != null) req.header("X-Hub-Signature-256", signature);
        return mvc.perform(req);
    }

    private static String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("test-secret".getBytes(UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(UTF_8)));
    }
}
