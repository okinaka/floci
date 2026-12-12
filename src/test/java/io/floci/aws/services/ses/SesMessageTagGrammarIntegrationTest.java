package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static io.floci.aws.services.ses.SesV1Requests.query;
import static io.floci.aws.services.ses.SesV2Requests.DESTINATION;
import static io.floci.aws.services.ses.SesV2Requests.TO;
import static io.floci.aws.services.ses.SesV2Requests.post;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * The message tags of a single send are checked on v1 SendEmail, SendRawEmail and
 * SendTemplatedEmail (InvalidParameterValue) and on v2 SendEmail (BadRequestException), after an
 * unknown configuration set and ahead of a paused one and of the sender verification.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SesMessageTagGrammarIntegrationTest {

    private static final String SENDER = "tag-grammar-sender@example.com";
    private static final String UNVERIFIED_SENDER = "tag-grammar-unverified@example.com";
    private static final String PAUSED_SET = "tag-grammar-paused";
    private static final String MISSING_SET = "tag-grammar-missing";
    private static final String BAD_NAME =
            "Invalid tag name <bad name>: only alphanumeric ASCII characters, '_',  '-' are allowed.";
    private static final String BAD_VALUE =
            "Invalid tag value <bad value>: only alphanumeric ASCII characters, '_',  '-' , '.', '@' are allowed.";
    private static final String V2_BAD_NAME_TAGS = "\"EmailTags\": [{\"Name\": \"bad name\", \"Value\": \"v\"}],";

    @Test
    @Order(1)
    void createSenderAndPausedConfigurationSet() {
        post("/v2/email/identities", "{\"EmailIdentity\": \"" + SENDER + "\"}").statusCode(200);
        post("/v2/email/configuration-sets", """
                {"ConfigurationSetName": "%s", "SendingOptions": {"SendingEnabled": false}}
                """.formatted(PAUSED_SET)).statusCode(200);
    }

    @Test
    void v2ValidTags_areAccepted() {
        v2Send(SENDER, """
                "EmailTags": [{"Name": "campaign_A-1", "Value": "v2.1@news-letter_a"}],""")
                .statusCode(200)
                .body("MessageId", notNullValue());
    }

    @Test
    void v2BadName_isABadRequest() {
        v2Refused(v2Send(SENDER, V2_BAD_NAME_TAGS), BAD_NAME);
    }

    @Test
    void v2BadValue_isABadRequest() {
        v2Refused(v2Send(SENDER, "\"EmailTags\": [{\"Name\": \"campaign\", \"Value\": \"bad value\"}],"), BAD_VALUE);
    }

    @Test
    void v2EmptyNameAndValue_mustBeSpecified() {
        v2Refused(v2Send(SENDER, "\"EmailTags\": [{\"Name\": \"\", \"Value\": \"v\"}],"),
                "The tag name must be specified.");
        v2Refused(v2Send(SENDER, "\"EmailTags\": [{\"Name\": \"campaign\", \"Value\": \"\"}],"),
                "The tag value must be specified.");
    }

    @Test
    void v2WhitespaceOnlyName_mustBeSpecified() {
        v2Refused(v2Send(SENDER, "\"EmailTags\": [{\"Name\": \" \", \"Value\": \"v\"}],"),
                "The tag name must be specified.");
    }

    @Test
    void v2MissingMembers_areModelViolations() {
        v2Refused(v2Send(UNVERIFIED_SENDER, "\"EmailTags\": [{\"Name\": \"campaign\"}],"),
                "1 validation error detected: Value at 'emailTags.1.member.value' failed to satisfy constraint: "
                        + "Member must not be null");
        v2Refused(v2Send(UNVERIFIED_SENDER, """
                "EmailTags": [{"Name": "campaign", "Value": "launch"}, {"Name": null}],"""),
                "2 validation errors detected: Value at 'emailTags.2.member.name' failed to satisfy constraint: "
                        + "Member must not be null; Value at 'emailTags.2.member.value' failed to satisfy "
                        + "constraint: Member must not be null");
    }

    @Test
    void v2RepeatedNameWithABadValue_isRefusedForTheValue() {
        v2Refused(v2Send(SENDER, """
                "EmailTags": [{"Name": "dup", "Value": "one"}, {"Name": "dup", "Value": "bad value"}],"""),
                BAD_VALUE);
    }

    @Test
    void v2RawMalformedMessageTagsHeader_isRefused() {
        v2Refused(post("/v2/email/outbound-emails", """
                {"FromEmailAddress": "%s", %s, "Content": {"Raw": {"Data": "%s"}}}
                """.formatted(UNVERIFIED_SENDER, DESTINATION, raw(UNVERIFIED_SENDER, "campaign"))),
                "Invalid header format: X-SES-MESSAGE-TAGS");
    }

    @Test
    void v2RepeatedName_isADuplicate() {
        v2Refused(v2Send(SENDER, """
                "EmailTags": [{"Name": "dup", "Value": "one"}, {"Name": "dup", "Value": "two"}],"""),
                "Duplicate tag <dup>");
    }

    @Test
    void v2SecondTag_isRefusedWhenTheFirstIsValid() {
        v2Refused(v2Send(SENDER, """
                "EmailTags": [{"Name": "campaign", "Value": "launch"}, {"Name": "ses:foo", "Value": "v"}],"""),
                "Invalid tag name <ses:foo>: only alphanumeric ASCII characters, '_',  '-' are allowed.");
    }

    @Test
    void v2MalformedAddress_isRefusedBeforeABadTag() {
        v2Refused(v2Send("no-at-sign", V2_BAD_NAME_TAGS), "Missing final '@domain'");
    }

    @Test
    void v2UnknownConfigurationSet_isRefusedBeforeABadTag() {
        v2Send(SENDER, V2_BAD_NAME_TAGS + "\"ConfigurationSetName\": \"" + MISSING_SET + "\",")
                .statusCode(404)
                .header("x-amzn-ErrorType", equalTo("NotFoundException"))
                .body("message", equalTo("Configuration set <" + MISSING_SET + "> does not exist."));
    }

    @Test
    void v2UnsupportedHeader_isRefusedBeforeABadTag() {
        v2Refused(post("/v2/email/outbound-emails", """
                {"FromEmailAddress": "%s",
                 %s
                 %s,
                 "Content": {"Simple": {
                    "Subject": {"Data": "Tags"},
                    "Body": {"Text": {"Data": "body"}},
                    "Headers": [{"Name": "Subject", "Value": "again"}]}}}
                """.formatted(SENDER, V2_BAD_NAME_TAGS, DESTINATION)), "Header <Subject> is not supported");
    }

    @Test
    void v2BadTag_isRefusedBeforeAPausedConfigurationSet() {
        v2Refused(v2Send(SENDER, V2_BAD_NAME_TAGS + "\"ConfigurationSetName\": \"" + PAUSED_SET + "\","), BAD_NAME);
    }

    @Test
    void v2ValidTag_leavesAPausedConfigurationSetToAnswer() {
        v2Send(UNVERIFIED_SENDER, "\"EmailTags\": [{\"Name\": \"campaign\", \"Value\": \"launch\"}],"
                + "\"ConfigurationSetName\": \"" + PAUSED_SET + "\",")
                .statusCode(400)
                .header("x-amzn-ErrorType", equalTo("SendingPausedException"))
                .body("message", equalTo("Sending is paused for configuration set " + PAUSED_SET));
    }

    @Test
    void v2BadTag_isRefusedBeforeAnUnverifiedSender() {
        v2Refused(v2Send(UNVERIFIED_SENDER, V2_BAD_NAME_TAGS), BAD_NAME);
    }

    @Test
    void v2RawMessageTagsHeader_isChecked() {
        v2Refused(post("/v2/email/outbound-emails", """
                {"FromEmailAddress": "%s", %s, "Content": {"Raw": {"Data": "%s"}}}
                """.formatted(UNVERIFIED_SENDER, DESTINATION, raw(UNVERIFIED_SENDER, "campaign=bad value"))),
                BAD_VALUE);
    }

    @Test
    void v2StoredTemplateBadTag_isRefusedBeforeAnUnverifiedSender() {
        v2Refused(post("/v2/email/outbound-emails", """
                {"FromEmailAddress": "%s", %s %s,
                 "Content": {"Template": {"TemplateName": "tag-grammar-template", "TemplateData": "{}"}}}
                """.formatted(UNVERIFIED_SENDER, V2_BAD_NAME_TAGS, DESTINATION)), BAD_NAME);
    }

    @Test
    void v2InlineTemplateBadTag_isRefusedBeforeAPausedConfigurationSet() {
        v2Refused(post("/v2/email/outbound-emails", """
                {"FromEmailAddress": "%s", %s %s, "ConfigurationSetName": "%s",
                 "Content": {"Template": {
                    "TemplateContent": {"Subject": "Tags", "Text": "body"}, "TemplateData": "{}"}}}
                """.formatted(SENDER, V2_BAD_NAME_TAGS, DESTINATION, PAUSED_SET)), BAD_NAME);
    }

    @Test
    void v2BulkTags_areNotChecked() {
        post("/v2/email/outbound-bulk-emails", """
                {"FromEmailAddress": "%s",
                 "DefaultEmailTags": [{"Name": "bad name", "Value": "bad value"}],
                 "DefaultContent": {"Template": {
                    "TemplateContent": {"Subject": "Tags", "Text": "body"}, "TemplateData": "{}"}},
                 "BulkEmailEntries": [{%s}]}
                """.formatted(SENDER, DESTINATION))
                .statusCode(200)
                .body("BulkEmailEntryResults[0].Status", equalTo("SUCCESS"));
    }

    @Test
    void v1SendEmailValidTags_areAccepted() {
        v1SendEmail(SENDER)
                .formParam("Tags.member.1.Name", "campaign_A-1")
                .formParam("Tags.member.1.Value", "v2.1@news-letter_a")
        .when().post("/").then()
                .statusCode(200)
                .body("SendEmailResponse.SendEmailResult.MessageId", notNullValue());
    }

    @Test
    void v1SendEmailBadName_isAnInvalidParameterValue() {
        v1Refused(v1SendEmail(SENDER)
                .formParam("Tags.member.1.Name", "bad name")
                .formParam("Tags.member.1.Value", "v"), BAD_NAME);
    }

    @Test
    void v1SendEmailLongValue_cannotExceed256Characters() {
        v1Refused(v1SendEmail(SENDER)
                .formParam("Tags.member.1.Name", "campaign")
                .formParam("Tags.member.1.Value", "v".repeat(257)), "Tag value cannot exceed 256 characters.");
    }

    @Test
    void v1SendEmailMalformedAddress_isRefusedBeforeABadTag() {
        v1Refused(v1SendEmail("no-at-sign")
                .formParam("Tags.member.1.Name", "bad name")
                .formParam("Tags.member.1.Value", "v"), "Missing final '@domain'");
    }

    @Test
    void v1SendEmailUnknownConfigurationSet_isRefusedBeforeABadTag() {
        v1SendEmail(SENDER)
                .formParam("ConfigurationSetName", MISSING_SET)
                .formParam("Tags.member.1.Name", "bad name")
                .formParam("Tags.member.1.Value", "v")
        .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ConfigurationSetDoesNotExist"));
    }

    @Test
    void v1SendEmailBadTag_isRefusedBeforeAPausedConfigurationSet() {
        v1Refused(v1SendEmail(SENDER)
                .formParam("ConfigurationSetName", PAUSED_SET)
                .formParam("Tags.member.1.Name", "campaign")
                .formParam("Tags.member.1.Value", "bad value"), BAD_VALUE);
    }

    @Test
    void v1SendEmailBadTag_isRefusedBeforeAnUnverifiedSender() {
        v1Refused(v1SendEmail(UNVERIFIED_SENDER)
                .formParam("Tags.member.1.Name", "dup")
                .formParam("Tags.member.1.Value", "one")
                .formParam("Tags.member.2.Name", "dup")
                .formParam("Tags.member.2.Value", "two"), "Duplicate tag <dup>");
    }

    @Test
    void v1SendEmailValidTag_leavesAnUnverifiedSenderToAnswer() {
        v1SendEmail(UNVERIFIED_SENDER)
                .formParam("Tags.member.1.Name", "campaign")
                .formParam("Tags.member.1.Value", "launch")
        .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("MessageRejected"))
                .body("ErrorResponse.Error.Message", startsWith("Email address is not verified."));
    }

    @Test
    void v1SendTemplatedEmailBadTag_isRefusedBeforeAnUnverifiedSender() {
        v1Refused(query("SendTemplatedEmail")
                .formParam("Source", UNVERIFIED_SENDER)
                .formParam("Destination.ToAddresses.member.1", TO)
                .formParam("Template", "tag-grammar-template")
                .formParam("TemplateData", "{}")
                .formParam("Tags.member.1.Name", "")
                .formParam("Tags.member.1.Value", "v"), "The tag name must be specified.");
    }

    @Test
    void v1SendRawEmailTagsParameter_isChecked() {
        v1Refused(query("SendRawEmail")
                .formParam("RawMessage.Data", raw(UNVERIFIED_SENDER, null))
                .formParam("Tags.member.1.Name", "bad name")
                .formParam("Tags.member.1.Value", "v"), BAD_NAME);
    }

    @Test
    void v1SendRawEmailMessageTagsHeader_isChecked() {
        v1Refused(query("SendRawEmail")
                .formParam("RawMessage.Data", raw(UNVERIFIED_SENDER, "campaign=launch, bad name=v")), BAD_NAME);
    }

    @Test
    void v1SendRawEmailBadHeaderTag_isRefusedBeforeAPausedConfigurationSet() {
        v1Refused(query("SendRawEmail")
                .formParam("ConfigurationSetName", PAUSED_SET)
                .formParam("RawMessage.Data", raw(SENDER, "campaign=bad value")), BAD_VALUE);
    }

    @Test
    void v1SendRawEmailUnknownConfigurationSet_isRefusedBeforeABadTag() {
        query("SendRawEmail")
                .formParam("ConfigurationSetName", MISSING_SET)
                .formParam("RawMessage.Data", raw(SENDER, "bad name=v"))
        .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ConfigurationSetDoesNotExist"));
    }

    @Test
    void v1SendRawEmailValidHeaderTag_leavesAPausedConfigurationSetToAnswer() {
        query("SendRawEmail")
                .formParam("ConfigurationSetName", PAUSED_SET)
                .formParam("RawMessage.Data", raw(UNVERIFIED_SENDER, "campaign=launch"))
        .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ConfigurationSetSendingPausedException"))
                .body("ErrorResponse.Error.Message",
                        equalTo("Sending is paused for configuration set " + PAUSED_SET));
    }

    @Test
    void v1SendEmailMissingValue_isAModelViolation() {
        v1SendEmail(UNVERIFIED_SENDER)
                .formParam("Tags.member.1.Name", "campaign")
        .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo("1 validation error detected: Value at "
                        + "'tags.1.member.value' failed to satisfy constraint: Member must not be null"));
    }

    @Test
    void v1SendEmailSkippedTagIndex_isAModelViolation() {
        v1SendEmail(UNVERIFIED_SENDER)
                .formParam("Tags.member.1.Name", "campaign")
                .formParam("Tags.member.1.Value", "launch")
                .formParam("Tags.member.3.Name", "bad name")
                .formParam("Tags.member.3.Value", "v")
        .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo("2 validation errors detected: Value at "
                        + "'tags.2.member.name' failed to satisfy constraint: Member must not be null; Value at "
                        + "'tags.2.member.value' failed to satisfy constraint: Member must not be null"));
    }

    @Test
    void v1SendTemplatedEmailMissingName_isAModelViolation() {
        query("SendTemplatedEmail")
                .formParam("Source", UNVERIFIED_SENDER)
                .formParam("Destination.ToAddresses.member.1", TO)
                .formParam("Template", "tag-grammar-template")
                .formParam("TemplateData", "{}")
                .formParam("Tags.member.1.Value", "launch")
        .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo("1 validation error detected: Value at "
                        + "'tags.1.member.name' failed to satisfy constraint: Member must not be null"));
    }

    @Test
    void v1SendEmailWhitespaceOnlyValue_mustBeSpecified() {
        v1Refused(v1SendEmail(UNVERIFIED_SENDER)
                .formParam("Tags.member.1.Name", "campaign")
                .formParam("Tags.member.1.Value", " "), "The tag value must be specified.");
    }

    @Test
    void v1SendRawEmailMalformedMessageTagsHeader_isRefused() {
        for (String header : new String[] {"=v", "campaign", "a=", "a=b,,c=d"}) {
            v1Refused(query("SendRawEmail").formParam("RawMessage.Data", raw(UNVERIFIED_SENDER, header)),
                    "Invalid header format: X-SES-MESSAGE-TAGS");
        }
    }

    @Test
    void v1SendRawEmailRequestTags_replaceABadHeaderUnchecked() {
        query("SendRawEmail")
                .formParam("RawMessage.Data", raw(UNVERIFIED_SENDER, "bad name=v"))
                .formParam("Tags.member.1.Name", "campaign")
                .formParam("Tags.member.1.Value", "launch")
        .when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("MessageRejected"));
    }

    @Test
    void v1SendRawEmailValidHeaderTags_areAccepted() {
        query("SendRawEmail")
                .formParam("RawMessage.Data", raw(SENDER, "campaign=launch, env=v2.1@news-letter_a"))
        .when().post("/").then()
                .statusCode(200)
                .body("SendRawEmailResponse.SendRawEmailResult.MessageId", notNullValue());
    }

    private static ValidatableResponse v2Send(String sender, String extraMembers) {
        return post("/v2/email/outbound-emails", """
                {"FromEmailAddress": "%s",
                 %s
                 %s,
                 "Content": {"Simple": {
                    "Subject": {"Data": "Tags"},
                    "Body": {"Text": {"Data": "body"}}}}}
                """.formatted(sender, extraMembers, DESTINATION));
    }

    private static void v2Refused(ValidatableResponse response, String message) {
        response.statusCode(400)
                .header("x-amzn-ErrorType", equalTo("BadRequestException"))
                .body("message", equalTo(message));
    }

    private static RequestSpecification v1SendEmail(String source) {
        return query("SendEmail")
                .formParam("Source", source)
                .formParam("Destination.ToAddresses.member.1", TO)
                .formParam("Message.Subject.Data", "Tags")
                .formParam("Message.Body.Text.Data", "body");
    }

    private static void v1Refused(RequestSpecification request, String message) {
        request.when().post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    private static String raw(String from, String messageTags) {
        String mime = "From: " + from + "\r\nTo: " + TO + "\r\nSubject: Tags\r\n"
                + (messageTags == null ? "" : "X-SES-MESSAGE-TAGS: " + messageTags + "\r\n")
                + "\r\nbody";
        return Base64.getEncoder().encodeToString(mime.getBytes(StandardCharsets.US_ASCII));
    }
}
