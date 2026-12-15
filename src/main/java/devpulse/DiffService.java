package devpulse;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class DiffService {

    private record Ref(String repo, String before, String after) {}

    private static final Logger log = LoggerFactory.getLogger(DiffService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern REPO = Pattern.compile("[\\w.-]+/[\\w.-]+");
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}");
    private static final String ZERO = "0".repeat(40);
    private static final int MAX_FILES = 50;

    private final JdbcClient jdbc;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final String apiUrl;
    private final String token;

    DiffService(JdbcClient jdbc,
                @Value("${devpulse.github-api-url}") String apiUrl,
                @Value("${devpulse.github-token}") String token) {
        this.jdbc = jdbc;
        this.apiUrl = apiUrl;
        this.token = token;
    }

    Diff diffFor(String delivery) {
        // Repo and commit IDs come from our own database (saved from a verified webhook), never from the
        // request, so callers cannot make this server fetch arbitrary URLs.
        Ref ref = jdbc.sql("SELECT repo, before_sha, after_sha FROM events WHERE delivery_id = :id")
                .param("id", delivery)
                .query((rs, i) -> new Ref(rs.getString("repo"), rs.getString("before_sha"), rs.getString("after_sha")))
                .optional()
                .orElseThrow(DiffService::notFound);

        String base = ref.before() == null ? ZERO : ref.before();
        if (ref.after() == null || !REPO.matcher(ref.repo()).matches()
                || !SHA.matcher(base).matches() || !SHA.matcher(ref.after()).matches()) {
            throw notFound();
        }

        return cached(ref.repo(), base, ref.after()).orElseGet(() -> {
            Diff fresh = fetch(ref.repo(), base, ref.after());
            store(ref.repo(), base, ref.after(), fresh);
            return fresh;
        });
    }

    private java.util.Optional<Diff> cached(String repo, String base, String head) {
        return jdbc.sql("""
                SELECT CAST(diff AS text) FROM diff_cache
                WHERE repo = :repo AND base_sha = :base AND head_sha = :head""")
                .param("repo", repo).param("base", base).param("head", head)
                .query(String.class)
                .optional()
                .map(DiffService::parse);
    }

    private void store(String repo, String base, String head, Diff diff) {
        jdbc.sql("""
                INSERT INTO diff_cache (repo, base_sha, head_sha, diff)
                VALUES (:repo, :base, :head, CAST(:diff AS jsonb))
                ON CONFLICT DO NOTHING""")
                .param("repo", repo).param("base", base).param("head", head)
                .param("diff", JSON.valueToTree(diff).toString())
                .update();
    }

    private Diff fetch(String repo, String base, String head) {
        boolean tipOnly = ZERO.equals(base); // new branch: there is nothing earlier to compare against
        String url = apiUrl + "/repos/" + repo + (tipOnly ? "/commits/" + head : "/compare/" + base + "..." + head);

        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "devpulse");
        if (!token.isBlank()) request.header("Authorization", "Bearer " + token);

        HttpResponse<String> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            log.warn("GitHub request failed for {}: {}", url, e.toString());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        }

        int code = response.statusCode();
        if (code == 404 || code == 422) throw notFound();                // private repo without a token, or commits gone
        if (code == 403 || code == 429) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE); // rate limited
        if (code != 200) {
            log.warn("GitHub returned {} for {}", code, url);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        }

        JsonNode files;
        try {
            files = JSON.readTree(response.body()).path("files");
        } catch (JsonProcessingException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        }

        List<Diff.FileDiff> out = new ArrayList<>();
        for (JsonNode f : files) {
            if (out.size() == MAX_FILES) break;
            out.add(new Diff.FileDiff(
                    f.path("filename").asText(), f.path("status").asText(),
                    f.path("additions").asInt(), f.path("deletions").asInt(),
                    f.hasNonNull("patch") ? f.get("patch").asText() : null)); // binary or huge files have no patch
        }
        return new Diff(tipOnly ? "commit" : "push", files.size() > MAX_FILES, out);
    }

    private static Diff parse(String json) {
        try {
            return JSON.readValue(json, Diff.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
