package com.gta.core.util;

import com.gta.core.error.ErrorCode;
import com.gta.core.error.GtaException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Thin git wrapper. Only gtaw performs git writes; agents never do (plan §5.2).
 *
 * <p>Every call runs with a fixed locale, so output never depends on the developer's language. A query whose answer
 * the scope check or the gate relies on fails closed: when git itself fails, it throws {@code ENV_GIT_FAILED} instead
 * of returning "nothing changed".
 */
public final class Git {
    /** HEAD of a repository without commits (an unborn branch). */
    public static final String NO_COMMIT = "0000000000000000000000000000000000000000";

    private static final Map<String, String> ENV = Map.of("LC_ALL", "C", "LANG", "C", "LANGUAGE", "C");
    private static final Duration TIMEOUT = Duration.ofMinutes(5);

    private final Path root;

    public Git(Path root) {
        this.root = root;
    }

    public boolean isRepo() {
        return git("rev-parse", "--is-inside-work-tree").ok();
    }

    public void requireRepo() {
        if (!isRepo()) {
            throw new GtaException(
                    ErrorCode.ENV_NOT_A_GIT_REPO,
                    root + " is not a git work tree",
                    "Run gta inside the service repository (git init if it is new)");
        }
        // git prints and reads some paths from the top of the work tree and others from the current folder: gta's
        // paths match both only at the top (plan §15, multi-module repositories)
        String prefix = git("rev-parse", "--show-prefix").output().trim();
        if (!prefix.isEmpty()) {
            throw new GtaException(
                    ErrorCode.ENV_NOT_A_GIT_REPO,
                    root + " is a subfolder (" + prefix + ") of a git work tree",
                    "Install gta at the top of the repository and set build.module to the service module");
        }
    }

    /** The current commit, or {@link #NO_COMMIT} when the branch has no commit yet. */
    public String head() {
        ProcessRunner.Result r = git("rev-parse", "--verify", "-q", "HEAD");
        if (r.ok()) {
            return r.output().trim();
        }
        if (r.output().isBlank()) {
            return NO_COMMIT; // --verify -q prints nothing when HEAD does not exist yet
        }
        throw failed("rev-parse HEAD", r);
    }

    /** Whether {@code ref} names a commit in this repository. */
    public boolean refExists(String ref) {
        return git("rev-parse", "--verify", "-q", ref + "^{commit}").ok();
    }

    /** Paths (relative, forward slashes) that differ from HEAD, including untracked, non-ignored files. */
    public Set<String> dirtyPaths() {
        ProcessRunner.Result r = git("status", "--porcelain=v1", "-z", "--untracked-files=all");
        if (!r.ok()) {
            throw failed("status", r);
        }
        Set<String> paths = new LinkedHashSet<>();
        String[] entries = r.output().split("\0");
        for (int i = 0; i < entries.length; i++) {
            String e = entries[i];
            if (e.length() < 4) {
                continue;
            }
            // a rename or copy is reported in the index column, or in the work-tree one after `git add -N`
            String xy = e.substring(0, 2);
            paths.add(e.substring(3));
            if ((xy.indexOf('R') >= 0 || xy.indexOf('C') >= 0) && i + 1 < entries.length) {
                i++;
                if (xy.indexOf('R') >= 0) {
                    paths.add(entries[i]); // the source of a rename disappeared: it is a change too
                }
            }
        }
        return paths;
    }

    /** A commit between two revisions and the files it touched (against its first parent). */
    public record Commit(String sha, List<String> files) {}

    /**
     * Commits reachable from HEAD but not from {@code since}, oldest first, in one git call. When {@code since} is
     * {@link #NO_COMMIT}, every commit counts. A {@code since} that no longer exists or is no longer an ancestor of HEAD (history rewritten,
     * reset or switched) fails closed.
     */
    public List<Commit> commitsSince(String since) {
        List<Commit> out = new ArrayList<>();
        String head = head();
        if (head.equals(NO_COMMIT) || head.equals(since)) {
            return out;
        }
        String range;
        if (since == null || since.equals(NO_COMMIT)) {
            range = "HEAD";
        } else if (refExists(since)
                && git("merge-base", "--is-ancestor", since, "HEAD").ok()) {
            range = since + "..HEAD";
        } else {
            // a reset or a branch switch drops commits without adding any: the range would look empty
            throw new GtaException(
                    ErrorCode.ENV_GIT_FAILED,
                    "The baseline commit " + since + " no longer exists or is no longer in the history of HEAD",
                    "History was rewritten since the brief. Run ./gtaw next --takeover to restart the item from the current HEAD");
        }
        // --no-renames: a rename lists only its destination, which hides the deleted source
        ProcessRunner.Result log = git(
                "log", "--reverse", "-m", "--first-parent", "--no-renames", "--name-only", "--format=%x1e%H", range);
        if (!log.ok()) {
            throw failed("log", log);
        }
        for (String rec : log.output().split("\u001e")) {
            List<String> lines =
                    rec.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
            if (!lines.isEmpty()) {
                out.add(new Commit(
                        lines.get(0),
                        lines.subList(1, lines.size()).stream().distinct().toList()));
            }
        }
        return out;
    }

    /** Tracked in the index (which includes files that were only staged). */
    public boolean isTracked(String path) {
        return git("ls-files", "--error-unmatch", "--", path).ok();
    }

    /** Whether the file exists in the HEAD commit. */
    public boolean inHead(String path) {
        return git("cat-file", "-e", "HEAD:" + path).ok();
    }

    /** Puts a file back to its HEAD content (index and work tree). */
    public void restoreFromHead(String path) {
        ProcessRunner.Result r = git("checkout", "HEAD", "--", path);
        if (!r.ok()) {
            throw failed("checkout HEAD -- " + path, r);
        }
    }

    /** Removes a file from the index only (the work tree file is left alone). */
    public void unstage(String path) {
        ProcessRunner.Result r = git("rm", "--cached", "-q", "--", path);
        if (!r.ok()) {
            throw failed("rm --cached " + path, r);
        }
    }

    public Optional<String> show(String ref, String path) {
        ProcessRunner.Result r = git("show", ref + ":" + path);
        return r.ok() ? Optional.of(r.output()) : Optional.empty();
    }

    public List<String> listFiles(String ref, String dir) {
        ProcessRunner.Result r = git("ls-tree", "-r", "--name-only", ref, "--", dir);
        if (!r.ok()) {
            throw failed("ls-tree " + ref, r);
        }
        return lines(r.output());
    }

    public List<String> changedFiles(String baseRef) {
        ProcessRunner.Result r = git("diff", "--name-only", "--no-renames", baseRef + "...HEAD");
        if (!r.ok()) {
            throw failed("diff " + baseRef + "...HEAD", r);
        }
        return lines(r.output());
    }

    /** The commit the branch left {@code baseRef} at: what {@code baseRef...HEAD} compares against. */
    public String mergeBase(String baseRef) {
        ProcessRunner.Result mb = git("merge-base", baseRef, "HEAD");
        if (!mb.ok()) {
            throw failed("merge-base " + baseRef + " HEAD", mb);
        }
        return mb.output().strip();
    }

    /**
     * Line numbers of {@code path} (working tree) changed since it branched off {@code baseRef} (the merge base, as
     * {@link #changedFiles}): added or changed lines, from the hunks of {@code git diff -U0}. Every line of an
     * untracked file is new.
     */
    public java.util.Set<Integer> changedLines(String baseRef, String path) {
        if (!isTracked(path)) {
            Set<Integer> all = new TreeSet<>();
            try {
                // counted on bytes: a source file in ISO-8859-1 has its lines too
                byte[] bytes = Files.readAllBytes(root.resolve(path));
                int n = 0;
                for (byte b : bytes) {
                    if (b == '\n') {
                        n++;
                    }
                }
                if (bytes.length > 0 && bytes[bytes.length - 1] != '\n') {
                    n++; // a last line without a line break
                }
                for (int i = 1; i <= n; i++) {
                    all.add(i);
                }
            } catch (IOException e) {
                // unreadable: no lines
            }
            return all;
        }
        String base = mergeBase(baseRef);
        ProcessRunner.Result r = git("diff", "-U0", base, "--", path);
        if (!r.ok()) {
            throw failed("diff -U0 " + base + " -- " + path, r);
        }
        return hunkLines(r.output());
    }

    /** New-side line numbers of {@code @@ -a,b +c,d @@} hunks; {@code d = 0} (a pure deletion) adds none. */
    static java.util.Set<Integer> hunkLines(String diff) {
        java.util.Set<Integer> out = new java.util.TreeSet<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^@@ -\\S+ \\+(\\d+)(?:,(\\d+))? @@")
                .matcher(diff);
        while (m.find()) {
            int start = Integer.parseInt(m.group(1));
            int count = m.group(2) == null ? 1 : Integer.parseInt(m.group(2));
            for (int i = 0; i < count; i++) {
                out.add(start + i);
            }
        }
        return out;
    }

    /**
     * Commits exactly the given paths (never {@code git add -A}). Returns the new HEAD, or empty when nothing changed.
     * When the commit fails, the paths are unstaged again, so the index is as it was before. A path that is neither in
     * the work tree nor tracked (an untracked file deleted since) has nothing to commit and is skipped; a file of HEAD
     * whose deletion is already staged ({@code git mv}, {@code git rm}) is committed as deleted.
     */
    public Optional<String> commit(List<String> given, String message) {
        List<String> toAdd = given.stream()
                .filter(p -> Files.exists(root.resolve(p)) || isTracked(p))
                .toList();
        List<String> paths =
                given.stream().filter(p -> toAdd.contains(p) || inHead(p)).toList();
        if (paths.isEmpty()) {
            return Optional.empty();
        }
        if (!toAdd.isEmpty()) { // git add refuses a path that is in neither the index nor the work tree
            List<String> add = ProcessRunner.cmd("git", "add", "--");
            add.addAll(toAdd);
            ProcessRunner.Result added = ProcessRunner.run(root, TIMEOUT, ENV, add);
            if (!added.ok()) {
                throw failed("add", added);
            }
        }
        List<String> staged = ProcessRunner.cmd("git", "diff", "--cached", "--quiet", "--");
        staged.addAll(paths);
        if (ProcessRunner.run(root, TIMEOUT, ENV, staged).ok()) {
            return Optional.empty(); // exit 0: nothing staged for these paths
        }
        List<String> commit = ProcessRunner.cmd("git", "commit", "--no-verify", "-m", message, "--");
        commit.addAll(paths);
        ProcessRunner.Result r = ProcessRunner.run(root, TIMEOUT, ENV, commit);
        if (!r.ok()) {
            List<String> reset = ProcessRunner.cmd("git", "reset", "-q", "--");
            reset.addAll(paths);
            ProcessRunner.run(root, TIMEOUT, ENV, reset);
            throw new GtaException(
                    ErrorCode.ENV_GIT_FAILED,
                    "git commit failed: " + firstLine(r.output()),
                    "Fix the git setup (user.name and user.email; commit signing must work without a prompt), then submit again");
        }
        return Optional.of(head());
    }

    /** A detached checkout of {@code ref} at {@code dir}, sharing this repository's objects. */
    public void addWorktree(Path dir, String ref) {
        ProcessRunner.Result r = git("worktree", "add", "--detach", "--force", dir.toString(), ref);
        if (!r.ok()) {
            throw failed("worktree add", r);
        }
    }

    /** Removes a worktree made by {@link #addWorktree}; never fails, a leftover is pruned by the next call. */
    public void removeWorktree(Path dir) {
        git("worktree", "remove", "--force", dir.toString());
        git("worktree", "prune");
    }

    private ProcessRunner.Result git(String... args) {
        // paths as they are: without it git prints a non-ASCII path quoted and octal-escaped ("\346\226\207.java")
        // and without the "LF will be replaced by CRLF" warning (core.autocrlf); stderr is kept apart from the output
        // gtaw parses, so no other warning or hint ends up in it
        List<String> cmd = ProcessRunner.cmd("git", "-c", "core.quotePath=false", "-c", "core.safecrlf=false");
        cmd.addAll(List.of(args));
        return ProcessRunner.run(root, TIMEOUT, ENV, cmd, true);
    }

    private GtaException failed(String what, ProcessRunner.Result r) {
        return new GtaException(
                ErrorCode.ENV_GIT_FAILED,
                "git " + what + " failed: " + firstLine(r.output()),
                "Run the same git command in " + root + " to see why (a stale .git/index.lock, or 'dubious ownership':"
                        + " git config --global --add safe.directory <path>)");
    }

    private static String firstLine(String s) {
        return s.strip().lines().findFirst().orElse("(no output)");
    }

    private static List<String> lines(String output) {
        List<String> out = new ArrayList<>();
        for (String line : output.split("\\R")) {
            if (!line.isBlank()) {
                out.add(line.trim());
            }
        }
        return out;
    }
}
