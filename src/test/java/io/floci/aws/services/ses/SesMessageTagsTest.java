package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ses.model.MessageTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The message tag grammar of {@link SesMessageTags#require(List)}. The sentences, the 256 limit and
 * every precedence asserted here are probe-confirmed, except the case marked as Floci's own.
 */
class SesMessageTagsTest {

    private static final String NAME_SUFFIX = ">: only alphanumeric ASCII characters, '_',  '-' are allowed.";
    private static final String VALUE_SUFFIX =
            ">: only alphanumeric ASCII characters, '_',  '-' , '.', '@' are allowed.";

    @Test
    void noTagsAreAccepted() {
        assertDoesNotThrow(() -> SesMessageTags.require(null));
        assertDoesNotThrow(() -> SesMessageTags.require(List.of()));
    }

    @Test
    void everyAllowedCharacterIsAccepted() {
        assertDoesNotThrow(() -> SesMessageTags.require(List.of(
                new MessageTag("campaign", "launch"),
                new MessageTag("a_B-9", "v2.1@news-letter_a"))));
    }

    @Test
    void a256CharacterNameAndValueAreAccepted() {
        assertDoesNotThrow(() -> SesMessageTags.require(List.of(
                new MessageTag("n".repeat(256), "v".repeat(256)))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ses:foo", "two words", "dot.ted", "at@sign", "café", " a", "a=b"})
    void nameOutsideTheAlphabetIsRefused(String name) {
        assertEquals("Invalid tag name <" + name + NAME_SUFFIX, refusal(new MessageTag(name, "value")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"two words", "a:b", "a/b", "café", "a ", "a+b"})
    void valueOutsideTheAlphabetIsRefused(String value) {
        assertEquals("Invalid tag value <" + value + VALUE_SUFFIX, refusal(new MessageTag("name", value)));
    }

    @Test
    void nameAndValueLongerThan256AreRefused() {
        assertEquals("Tag name cannot exceed 256 characters.",
                refusal(new MessageTag("n".repeat(257), "value")));
        assertEquals("Tag value cannot exceed 256 characters.",
                refusal(new MessageTag("name", "v".repeat(257))));
    }

    @Test
    void emptyNameAndValueAreRefused() {
        assertEquals("The tag name must be specified.", refusal(new MessageTag("", "value")));
        assertEquals("The tag value must be specified.", refusal(new MessageTag("name", "")));
    }

    @Test
    void whitespaceOnlyNameAndValueCountAsUnspecified() {
        assertEquals("The tag name must be specified.", refusal(new MessageTag(" ", "value")));
        assertEquals("The tag value must be specified.", refusal(new MessageTag("name", " ")));
    }

    @Test
    void repeatedNameIsRefusedWithoutAFullStop() {
        assertEquals("Duplicate tag <dup>",
                refusal(new MessageTag("dup", "one"), new MessageTag("other", "two"), new MessageTag("dup", "three")));
    }

    @Test
    void firstOffendingTagInListOrderIsReported() {
        assertEquals("Invalid tag value <bad value" + VALUE_SUFFIX,
                refusal(new MessageTag("fine", "ok"), new MessageTag("first", "bad value"),
                        new MessageTag("bad name", "ok")));
    }

    @Test
    void nameIsReportedAheadOfTheValueOfTheSameTag() {
        assertEquals("Invalid tag name <bad name" + NAME_SUFFIX, refusal(new MessageTag("bad name", "bad value")));
        assertEquals("The tag name must be specified.", refusal(new MessageTag("", "")));
    }

    @Test
    void refusalIsAnInvalidParameterValue() {
        AwsException e = assertThrows(AwsException.class,
                () -> SesMessageTags.require(List.of(new MessageTag("bad name", "value"))));
        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    // Floci's own: AWS answers a missing member as a model violation, which the handlers raise
    // before this check, so the wording only guards a caller that skips them.
    @Test
    void missingMemberIsWordedLikeAnEmptyOne() {
        assertEquals("The tag name must be specified.", refusal(new MessageTag(null, "value")));
        assertEquals("The tag value must be specified.", refusal(new MessageTag("name", null)));
    }

    @Test
    void lengthIsReportedAheadOfTheCharacters() {
        assertEquals("Tag name cannot exceed 256 characters.",
                refusal(new MessageTag("bad name ".repeat(40), "value")));
        assertEquals("Tag value cannot exceed 256 characters.",
                refusal(new MessageTag("name", "bad value ".repeat(40))));
    }

    @Test
    void repeatedNameIsReportedAfterItsOwnValueAndAheadOfLaterTags() {
        assertEquals("Invalid tag value <bad value" + VALUE_SUFFIX,
                refusal(new MessageTag("dup", "one"), new MessageTag("dup", "bad value")));
        assertEquals("Invalid tag value <bad value" + VALUE_SUFFIX,
                refusal(new MessageTag("dup", "bad value"), new MessageTag("dup", "two")));
        assertEquals("Invalid tag value <bad value" + VALUE_SUFFIX,
                refusal(new MessageTag("dup", "one"), new MessageTag("other", "bad value"),
                        new MessageTag("dup", "two")));
        assertEquals("Duplicate tag <dup>",
                refusal(new MessageTag("dup", "one"), new MessageTag("dup", "two"), new MessageTag("bad name", "v")));
    }

    @Test
    void namesThatDifferInCaseAreNotARepeat() {
        assertDoesNotThrow(() -> SesMessageTags.require(List.of(
                new MessageTag("Campaign", "one"), new MessageTag("campaign", "two"))));
    }

    private static String refusal(MessageTag... tags) {
        return assertThrows(AwsException.class, () -> SesMessageTags.require(List.of(tags))).getMessage();
    }
}
