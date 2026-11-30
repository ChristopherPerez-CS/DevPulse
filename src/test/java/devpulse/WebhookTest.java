package devpulse;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HexFormat;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = "devpulse.webhook-secret=test-secret")
@AutoConfigureMockMvc
@Testcontainers
class WebhookTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    static final String PUSH = """
        {"ref":"refs/heads/feature-x","repository":{"full_name":"acme/app"},"sender":{"login":"alice"},
         "commits":[{"added":["a.txt"],"modified":["b.txt"],"removed":[]},
                    {"added":[],"modified":["b.txt"],"removed":["c.txt"]}]}""";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;

    @BeforeEach
    void reset() {
        jdbc.sql("DELETE FROM events").update();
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
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:3000"));
    }

    @Test
    void otherOriginsAreBlocked() throws Exception {
        mvc.perform(get("/events").header("Origin", "http://evil.example"))
                .andExpect(status().isForbidden());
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
