package devpulse;

import java.util.List;

/**
 * Changes for one push. {@code scope} is "push" (base..head) or "commit" (only the tip commit,
 * used when a branch is first created and there is no previous commit to compare against).
 */
public record Diff(String scope, boolean truncated, List<FileDiff> files) {

    public record FileDiff(String filename, String status, int additions, int deletions, String patch) {}
}
