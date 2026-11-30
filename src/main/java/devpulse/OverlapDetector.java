package devpulse;

import java.util.Collection;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class OverlapDetector {

    // The "recent activity" window lives here, in one place.
    private static final String RECENT = "e.received_at > now() - interval '7 days'";

    // Conflicts caused by one new push: same repo, different branch AND different author, shared file.
    private static final String FIND = """
            SELECT e.branch, e.author, array_agg(DISTINCT t.file ORDER BY t.file) AS shared
            FROM events e, jsonb_array_elements_text(e.files) AS t(file)
            WHERE e.repo = :repo
              AND e.branch <> :branch
              AND e.author <> :author
              AND %s
              AND t.file IN (:files)
            GROUP BY e.branch, e.author""".formatted(RECENT);

    // Every current conflict, each pair of branches listed once.
    private static final String CURRENT = """
            WITH recent AS (
                SELECT DISTINCT e.repo, e.branch, e.author, t.file
                FROM events e, jsonb_array_elements_text(e.files) AS t(file)
                WHERE %s
            )
            SELECT a.repo, a.branch, a.author, b.branch AS other_branch, b.author AS other_author,
                   array_agg(a.file ORDER BY a.file) AS shared
            FROM recent a
            JOIN recent b ON a.repo = b.repo AND a.file = b.file
                         AND a.branch < b.branch AND a.author <> b.author
            GROUP BY a.repo, a.branch, a.author, b.branch, b.author
            ORDER BY a.repo, a.branch, b.branch""".formatted(RECENT);

    private final JdbcClient jdbc;

    OverlapDetector(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Overlap> find(String repo, String branch, String author, Collection<String> files) {
        if (files.isEmpty()) return List.of(); // IN () is invalid SQL, and nothing can overlap anyway
        return jdbc.sql(FIND)
                .param("repo", repo)
                .param("branch", branch)
                .param("author", author)
                .param("files", files)
                .query((rs, i) -> new Overlap(repo, branch, author,
                        rs.getString("branch"), rs.getString("author"),
                        List.of((String[]) rs.getArray("shared").getArray())))
                .list();
    }

    List<Overlap> current() {
        return jdbc.sql(CURRENT)
                .query((rs, i) -> new Overlap(
                        rs.getString("repo"), rs.getString("branch"), rs.getString("author"),
                        rs.getString("other_branch"), rs.getString("other_author"),
                        List.of((String[]) rs.getArray("shared").getArray())))
                .list();
    }
}
