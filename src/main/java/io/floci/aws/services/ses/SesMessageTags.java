package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ses.model.MessageTag;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The grammar AWS applies to the message tags of a single send: v1 {@code SendEmail},
 * {@code SendRawEmail} (its {@code Tags} and the {@code X-SES-MESSAGE-TAGS} header alike) and
 * {@code SendTemplatedEmail}, and v2 {@code SendEmail} (probe-confirmed, sentences included). The
 * first offending tag in list order is reported, its name ahead of its value. The v2 controller
 * remaps the code to BadRequestException.
 *
 * <p>Within a tag the length is checked ahead of the characters, and a repeated name is reported
 * at its second occurrence, after that tag's own name and value; names are compared exactly, and a
 * whitespace-only name or value counts as unspecified (all probe-confirmed). A missing member is a
 * model violation the handlers answer before the send reaches this check.
 */
final class SesMessageTags {

    static final int MAX_LENGTH = 256;

    private SesMessageTags() {
    }

    static void require(List<MessageTag> tags) {
        if (tags == null) {
            return;
        }
        Set<String> names = new HashSet<>();
        for (MessageTag tag : tags) {
            requireName(tag.name());
            requireValue(tag.value());
            if (!names.add(tag.name())) {
                throw invalid("Duplicate tag <" + tag.name() + ">");
            }
        }
    }

    private static void requireName(String name) {
        if (name == null || name.isBlank()) {
            throw invalid("The tag name must be specified.");
        }
        if (name.length() > MAX_LENGTH) {
            throw invalid("Tag name cannot exceed " + MAX_LENGTH + " characters.");
        }
        if (!name.chars().allMatch(SesMessageTags::isNameCharacter)) {
            throw invalid("Invalid tag name <" + name
                    + ">: only alphanumeric ASCII characters, '_',  '-' are allowed.");
        }
    }

    private static void requireValue(String value) {
        if (value == null || value.isBlank()) {
            throw invalid("The tag value must be specified.");
        }
        if (value.length() > MAX_LENGTH) {
            throw invalid("Tag value cannot exceed " + MAX_LENGTH + " characters.");
        }
        if (!value.chars().allMatch(c -> isNameCharacter(c) || c == '.' || c == '@')) {
            throw invalid("Invalid tag value <" + value
                    + ">: only alphanumeric ASCII characters, '_',  '-' , '.', '@' are allowed.");
        }
    }

    private static boolean isNameCharacter(int c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }
}
