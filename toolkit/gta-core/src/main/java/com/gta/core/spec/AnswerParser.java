package com.gta.core.spec;

import com.gta.core.error.ErrorCode;
import com.gta.core.error.GtaException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses what the human typed (plan §3.5), passed verbatim by the orchestrator to {@code gtaw answer}.
 * <ul>
 *   <li>Answers: {@code "R3: 1A 2B rest default"} (round prefix optional; the Chinese aliases 其余默认/其他默认 are accepted)</li>
 *   <li>{@code "OK"} at the start of the reply takes every recommended answer (plan §5.10), alone or with picks:
 *       {@code "OK, 2B"}; aliases 好, 好的, 确认, 同意</li>
 *   <li>Own answers, one per line: {@code "2: retry twice, then give up"}</li>
 *   <li>Approval: {@code "approve order.create@R4"} (the Chinese alias 批准 is accepted); on an approval prompt a plain
 *       {@code "OK"} approves the revision the prompt shows</li>
 *   <li>Choice for a pending decision (defect confirmation, escalation): a single letter, e.g. {@code "A"}, or {@code "OK"}
 *       for the recommended one</li>
 * </ul>
 */
public final class AnswerParser {
    /**
     * An approval is the whole reply and nothing else: "不批准 order.create@R2" or "approve order.create@R2 after q2 is fixed"
     * must never count as approval.
     */
    private static final Pattern APPROVAL = Pattern.compile(
            "^\\s*(?:批准\\s*|approve\\s+)([a-z][a-z0-9-]*\\.[a-z][a-z0-9-]*)@(R\\d+)\\s*[.。!！]?\\s*$",
            Pattern.CASE_INSENSITIVE);
    /** Mentions an approval phrase without being one: refused explicitly instead of being read as answers. */
    private static final Pattern APPROVAL_MENTION = Pattern.compile("批准|approve", Pattern.CASE_INSENSITIVE);

    private static final Pattern ROUND = Pattern.compile("^\\s*(R\\d+)\\s*[:：]", Pattern.CASE_INSENSITIVE);
    private static final Pattern PICK =
            Pattern.compile("(?<![A-Za-z0-9])(\\d{1,2})\\s*[:：]?\\s*([A-Za-z])(?![A-Za-z])");
    private static final Pattern REST_DEFAULT = Pattern.compile("其余默认|其他默认|rest\\s+default", Pattern.CASE_INSENSITIVE);
    private static final Pattern CHOICE = Pattern.compile("^\\s*([A-Za-z])\\s*[).、]?\\s*$");
    /**
     * {@code OK} only at the start of the reply, so "not ok", "不好" or "不同意" never read as taking the recommendations.
     */
    private static final Pattern OK =
            Pattern.compile("^\\s*(?:ok|okay|好的|好|确认|確認|同意)(?=$|[\\s,，;；。.!！])", Pattern.CASE_INSENSITIVE);
    /** A reply that is nothing but OK: "OK, but change 3" is a change request, not a plain OK. */
    private static final Pattern PLAIN_OK =
            Pattern.compile("^\\s*(?:ok|okay|好的|好|确认|確認|同意)[\\s,，;；。.!！]*$", Pattern.CASE_INSENSITIVE);
    /**
     * "2: retry twice" at the start of a line, after a comma ("OK, 2: retry twice"), after a leading OK ("OK 2: retry
     * twice") or after a pick ("1A 2: retry twice"), running to the end of the line;
     * "2: B" (a letter alone, or followed by another pick, another answer or "rest default", as in "1: A 2: B") is a
     * pick, not an own answer.
     */
    private static final Pattern OWN_ANSWER = Pattern.compile("(?m)(?:^|[,，;；、]"
            + "|(?<=^\\s{0,8}(?i:ok|okay|好的|好|确认|確認|同意))"
            + "|(?<=(?<![A-Za-z0-9])\\d{1,2}\\s{0,4}[:：]?\\s{0,4}[A-Za-z]\\s{1,4}))"
            + "\\s*(\\d{1,2})\\s*[:：]\\s*"
            + "(?![A-Za-z](?:\\s*(?:$|[,，;；、])|\\s+(?:\\d{1,2}\\s*[:：]|\\d{1,2}\\s*[A-Za-z](?![A-Za-z])"
            + "|其余默认|其他默认|rest\\s+default)))"
            + "(\\S.*?)\\s*$");

    /** "2: retry twice" left over after the picks: an own answer that does not start a line ("1A 2: retry twice"). */
    private static final Pattern STRAY_OWN_ANSWER = Pattern.compile("(?<![A-Za-z0-9])\\d{1,2}\\s*[:：]\\s*\\S");

    public sealed interface Parsed permits Answers, Approval, Choice {}

    /**
     * @param acceptRecommended {@code OK}: every question without a pick or own answer takes its recommended option
     * @param ownAnswers question number → the person's own words
     */
    public record Answers(
            String round,
            Map<String, String> picks,
            boolean restDefault,
            boolean acceptRecommended,
            Map<String, String> ownAnswers)
            implements Parsed {
        public Answers(String round, Map<String, String> picks, boolean restDefault) {
            this(round, picks, restDefault, false, Map.of());
        }
    }

    public record Approval(String flowId, String rev) implements Parsed {}

    public record Choice(String letter) implements Parsed {}

    private AnswerParser() {}

    /**
     * The reply is a bare {@code OK} and nothing else: it approves the shown revision, takes a decision's recommended
     * option or a test author's recommended answer (plan §5.10). Any other words make it a change request or an answer.
     */
    public static boolean isPlainOk(String text) {
        return text != null && PLAIN_OK.matcher(text).matches();
    }

    public static Parsed parse(String text) {
        Matcher a = APPROVAL.matcher(text);
        if (a.matches()) {
            return new Approval(a.group(1), a.group(2).toUpperCase(Locale.ROOT));
        }
        // an own answer may say "approve" ("2: a manager must approve refunds"): only the rest is an approval attempt
        if (APPROVAL_MENTION.matcher(OWN_ANSWER.matcher(text).replaceAll("")).find()
                && !ROUND.matcher(text).find()) {
            throw new GtaException(
                    ErrorCode.USAGE_UNPARSEABLE_ANSWER,
                    "Not an approval: " + text,
                    "To approve, reply with exactly 'approve <flow>@<rev>' and nothing else;"
                            + " to ask for changes, say what to change without the word approve");
        }
        Matcher c = CHOICE.matcher(text);
        if (c.find()) {
            return new Choice(c.group(1).toUpperCase(Locale.ROOT));
        }
        String round = null;
        Matcher r = ROUND.matcher(text);
        String body = text;
        if (r.find()) {
            round = r.group(1).toUpperCase(Locale.ROOT);
            body = text.substring(r.end());
        }
        Map<String, String> own = new LinkedHashMap<>();
        Matcher o = OWN_ANSWER.matcher(body);
        StringBuilder rest0 = new StringBuilder();
        int last = 0;
        while (o.find()) {
            own.put(o.group(1), o.group(2));
            rest0.append(body, last, o.start());
            last = o.end();
        }
        rest0.append(body.substring(last));
        String picksPart = rest0.toString(); // own answers are free text: no picks or OK are read from them
        Map<String, String> picks = new LinkedHashMap<>();
        Matcher p = PICK.matcher(picksPart);
        while (p.find()) {
            picks.put(p.group(1), p.group(2).toUpperCase(Locale.ROOT));
        }
        if (STRAY_OWN_ANSWER.matcher(PICK.matcher(picksPart).replaceAll(" ")).find()) {
            // never read it as no answer (or as "rest default") for that question
            throw new GtaException(
                    ErrorCode.USAGE_UNPARSEABLE_ANSWER,
                    "An own answer must start its line: " + text,
                    "Put each own answer on its own line, like '2: <your own answer>', or after a comma: '1A, 2: <your own answer>'");
        }
        boolean rest = REST_DEFAULT.matcher(picksPart).find();
        boolean ok = OK.matcher(picksPart).find();
        if (ok || !own.isEmpty()) {
            return new Answers(round, picks, rest, ok, own);
        }
        if (picks.isEmpty() && !rest) {
            boolean garbled = text.indexOf('\uFFFD') >= 0 || text.matches(".*\\?{2,}.*");
            throw new GtaException(
                    ErrorCode.USAGE_UNPARSEABLE_ANSWER,
                    "Cannot understand the answer: " + text,
                    garbled
                            ? "The terminal passed non-ASCII text in another encoding. Use the ASCII forms ('approve order.create@R4',"
                                    + " 'R3: 1A 2B rest default') or write the reply to a UTF-8 file and run ./gtaw answer --file <path>"
                            : "Reply OK to take the recommended answers, a letter per question like '2B', or '2: <your own answer>'");
        }
        return new Answers(round, picks, rest);
    }
}
