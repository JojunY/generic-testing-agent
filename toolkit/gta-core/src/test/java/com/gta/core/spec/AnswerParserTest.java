package com.gta.core.spec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.gta.core.error.ErrorCode;
import com.gta.core.error.GtaException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AnswerParserTest {

    @Test
    void shouldParseRoundPicksAndRestDefault() {
        AnswerParser.Answers a = assertInstanceOf(AnswerParser.Answers.class, AnswerParser.parse("R3: 1A 2b 其余默认"));

        assertEquals("R3", a.round());
        assertEquals(Map.of("1", "A", "2", "B"), a.picks());
        assertTrue(a.restDefault());
    }

    @Test
    void shouldAcceptAsciiRestDefault() {
        AnswerParser.Answers a =
                assertInstanceOf(AnswerParser.Answers.class, AnswerParser.parse("R1: 1B rest default"));

        assertTrue(a.restDefault());
    }

    @Test
    void shouldParseApprovalInChineseAndEnglish() {
        assertEquals(new AnswerParser.Approval("order.create", "R4"), AnswerParser.parse("批准 order.create@R4"));
        assertEquals(new AnswerParser.Approval("order.create", "R4"), AnswerParser.parse("approve order.create@R4"));
    }

    @Test
    void shouldParseSingleChoice() {
        assertEquals(new AnswerParser.Choice("A"), AnswerParser.parse(" a) "));
    }

    @Test
    void shouldPointToAsciiFormsWhenTheTerminalMangledTheReply() {
        GtaException e = assertThrows(GtaException.class, () -> AnswerParser.parse("?? order.create@R2"));

        assertTrue(e.hint().contains("approve order.create@R4"), e.hint());
    }

    @Test
    void shouldNeverReadANegatedOrConditionalReplyAsApproval() {
        for (String reply : List.of(
                "不批准 order.create@R2",
                "不批准 order.create@R2，q2 还要改",
                "don't approve order.create@R2 yet",
                "approve order.create@R2 after q2 is fixed")) {
            assertThrows(GtaException.class, () -> AnswerParser.parse(reply), reply);
        }
        assertEquals(new AnswerParser.Approval("order.create", "R2"), AnswerParser.parse("  批准 order.create@R2。 "));
    }

    @Test
    void shouldCountOnlyABareOkAsPlainOk() {
        for (String ok : java.util.List.of("OK", " ok. ", "Okay!", "好的", "确认。", "同意")) {
            assertTrue(AnswerParser.isPlainOk(ok), ok);
        }
        for (String more : java.util.List.of("OK, but change scenario 3", "ok 2B", "not ok", "不同意", "", "use 10")) {
            assertFalse(AnswerParser.isPlainOk(more), more + " says more than OK");
        }
        assertFalse(AnswerParser.isPlainOk(null));
    }

    @Test
    void shouldReadOkAsTakingTheRecommendationsOnlyAtTheStart() {
        AnswerParser.Answers ok = (AnswerParser.Answers) AnswerParser.parse("OK");
        assertTrue(ok.acceptRecommended());

        AnswerParser.Answers mixed = (AnswerParser.Answers) AnswerParser.parse("R2: ok, 2B");
        assertTrue(mixed.acceptRecommended());
        assertEquals(java.util.Map.of("2", "B"), mixed.picks());
        assertEquals("R2", mixed.round());
        assertTrue(((AnswerParser.Answers) AnswerParser.parse("好的")).acceptRecommended());

        for (String notOk : java.util.List.of("not ok", "不同意", "不好")) {
            assertThrows(
                    GtaException.class, () -> AnswerParser.parse(notOk), notOk + " must not take the recommendations");
        }
    }

    @Test
    void shouldReadOwnAnswersAsFreeText() {
        AnswerParser.Answers a =
                (AnswerParser.Answers) AnswerParser.parse("OK\n2: retry twice, then answer 503 to 3A clients");

        assertEquals(java.util.Map.of("2", "retry twice, then answer 503 to 3A clients"), a.ownAnswers());
        assertTrue(a.picks().isEmpty(), "letters inside an own answer are not picks: " + a.picks());
        assertTrue(a.acceptRecommended());
        assertEquals(java.util.Map.of("2", "B"), ((AnswerParser.Answers) AnswerParser.parse("2: B")).picks());
    }

    @Test
    void shouldReadAnOwnAnswerRightAfterOk() {
        AnswerParser.Answers a = (AnswerParser.Answers) AnswerParser.parse("ok 2: retry twice");

        assertEquals(java.util.Map.of("2", "retry twice"), a.ownAnswers(), "not the recommended option for 2");
        assertTrue(a.acceptRecommended(), "the other questions take their recommendation");
    }

    @Test
    void shouldRefuseAnOwnAnswerThatDoesNotStartItsLine() {
        for (String reply : List.of("1A 2: retry twice", "1A 2: retry twice, rest default", "R2: 1A 2: retry")) {
            GtaException e = assertThrows(GtaException.class, () -> AnswerParser.parse(reply), reply);
            assertEquals(ErrorCode.USAGE_UNPARSEABLE_ANSWER, e.code(), reply);
        }
    }

    @Test
    void shouldReadColonPicksOnOneLineAsPicks() {
        AnswerParser.Answers a = (AnswerParser.Answers) AnswerParser.parse("R3: 1: A 2: B");
        assertEquals(java.util.Map.of("1", "A", "2", "B"), a.picks());
        assertTrue(a.ownAnswers().isEmpty(), a.ownAnswers().toString());

        AnswerParser.Answers rest = (AnswerParser.Answers) AnswerParser.parse("2: B rest default");
        assertEquals(java.util.Map.of("2", "B"), rest.picks());
        assertTrue(rest.restDefault());
        assertTrue(rest.ownAnswers().isEmpty(), rest.ownAnswers().toString());

        assertEquals(
                java.util.Map.of("2", "A manager signs off"),
                ((AnswerParser.Answers) AnswerParser.parse("2: A manager signs off")).ownAnswers(),
                "a sentence that starts with a one-letter word is still an own answer");
    }

    @Test
    void shouldReadAnOwnAnswerAfterACommaAndLetItSayApprove() {
        AnswerParser.Answers inline = (AnswerParser.Answers) AnswerParser.parse("OK, 2: a manager signs off");
        assertEquals(java.util.Map.of("2", "a manager signs off"), inline.ownAnswers());
        assertTrue(inline.picks().isEmpty(), "not a pick of option A: " + inline.picks());

        AnswerParser.Answers both = (AnswerParser.Answers) AnswerParser.parse("1: A, 2: retry twice");
        assertEquals(java.util.Map.of("1", "A"), both.picks());
        assertEquals(java.util.Map.of("2", "retry twice"), both.ownAnswers());

        AnswerParser.Answers approve =
                (AnswerParser.Answers) AnswerParser.parse("2: refunds over 1000 need a manager to approve");
        assertEquals(
                "refunds over 1000 need a manager to approve",
                approve.ownAnswers().get("2"));
    }

    @Test
    void shouldReadAnOwnAnswerThatFollowsAPickOnTheSameLine() {
        for (String reply : List.of("1A 2: retry twice", "1: A 2: retry twice", "1A、2: retry twice")) {
            AnswerParser.Answers a = (AnswerParser.Answers) AnswerParser.parse(reply);
            assertEquals(Map.of("1", "A"), a.picks(), reply);
            assertEquals(Map.of("2", "retry twice"), a.ownAnswers(), reply);
        }

        AnswerParser.Answers ok = (AnswerParser.Answers) AnswerParser.parse("OK 1A 2: never retry");
        assertTrue(ok.acceptRecommended());
        assertEquals(Map.of("1", "A"), ok.picks());
        assertEquals(Map.of("2", "never retry"), ok.ownAnswers(), "not the recommended option for 2");
    }

    @Test
    void shouldParseAChineseApprovalWithoutASpace() {
        assertEquals(new AnswerParser.Approval("order.create", "R4"), AnswerParser.parse("批准order.create@R4"));
        assertThrows(GtaException.class, () -> AnswerParser.parse("不批准order.create@R4"));
    }
}
