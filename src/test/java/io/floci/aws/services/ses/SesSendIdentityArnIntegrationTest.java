package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static io.floci.aws.services.ses.SesV2Requests.v2;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

/**
 * The identity ARN members of a send, as probed on AWS with an unverified sender: v1
 * {@code SourceArn} and {@code ReturnPathArn}, v1 raw {@code FromArn} and {@code ReturnPathArn}, v2
 * {@code FromEmailAddressIdentityArn} and {@code FeedbackForwardingEmailAddressIdentityArn}. A
 * value that is not an SES identity ARN of the region is refused, an identity of the caller's
 * account must cover its address, and an unverified address is then listed by its ARN. AWS answers
 * another account's identity with a 403; Floci accepts it as a delegate, which
 * {@code SesSendVerifiedSenderIntegrationTest} covers.
 */
@QuarkusTest
class SesSendIdentityArnIntegrationTest {

    private static final String ACCOUNT = "333333333333";
    private static final String AUTH_V1 =
            "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/us-east-1/email/aws4_request";
    private static final String AUTH_V2 =
            "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/us-east-1/ses/aws4_request";
    private static final String ALICE = "alice@identity-arn.floci.test";
    private static final String BOUNCE = "bounce@identity-arn.floci.test";
    private static final String VERIFIED = "alice@identity-arn-verified.floci.test";
    private static final String DOMAIN_ARN = "arn:aws:ses:us-east-1:" + ACCOUNT + ":identity/identity-arn.floci.test";
    private static final String OTHER_DOMAIN_ARN =
            "arn:aws:ses:us-east-1:" + ACCOUNT + ":identity/identity-arn-none.floci.test";
    private static final String OTHER_REGION_ARN =
            "arn:aws:ses:us-west-2:" + ACCOUNT + ":identity/identity-arn.floci.test";
    private static final String SNS_ARN = "arn:aws:sns:us-east-1:" + ACCOUNT + ":identity-arn-topic";
    private static final String CONFIGURATION_SET_ARN =
            "arn:aws:ses:us-east-1:" + ACCOUNT + ":configuration-set/identity-arn";
    private static final String FOREIGN_ARN = "arn:aws:ses:us-east-1:444444444444:identity/example.org";
    private static final String NOT_VERIFIED =
            "Email address is not verified. The following identities failed the check in region US-EAST-1: ";

    private static RequestSpecification sendEmail(String source) {
        return SesV1Requests.query(AUTH_V1, "SendEmail")
                .formParam("Source", source)
                .formParam("Destination.ToAddresses.member.1", "to@example.com")
                .formParam("Message.Subject.Data", "s")
                .formParam("Message.Body.Text.Data", "b");
    }

    private static String rawMessage(String from) {
        String raw = "From: " + from + "\r\nTo: to@example.com\r\nSubject: s\r\n\r\nbody";
        return Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static RequestSpecification sendRawEmail(String from) {
        return SesV1Requests.query(AUTH_V1, "SendRawEmail")
                .formParam("Destinations.member.1", "to@example.com")
                .formParam("RawMessage.Data", rawMessage(from));
    }

    private static RequestSpecification sendEmailV2(String from, String extraMembers) {
        return v2(AUTH_V2).body("""
                {
                    "FromEmailAddress": "%s",
                    %s
                    "Destination": {"ToAddresses": ["to@example.com"]},
                    "Content": {"Simple": {"Subject": {"Data": "s"}, "Body": {"Text": {"Data": "b"}}}}
                }
                """.formatted(from, extraMembers));
    }

    private static String member(String name, String value) {
        return "\"" + name + "\": \"" + value + "\",";
    }

    private static void verify(String address) {
        SesV1Requests.query(AUTH_V1, "VerifyEmailIdentity").formParam("EmailAddress", address)
            .when().post("/").then().statusCode(200);
    }

    private static void assertV1Error(RequestSpecification request, String code, String message) {
        request
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo(code))
            .body("ErrorResponse.Error.Message", equalTo(message));
    }

    private static void assertV2Error(RequestSpecification request, String type, String message) {
        request
        .when()
            .post("/v2/email/outbound-emails")
        .then()
            .statusCode(400)
            .body("__type", equalTo(type))
            .body("message", equalTo(message));
    }

    private static String notValid(String label, String arn) {
        return "The " + label + " ARN <" + arn + "> is not a valid SES identity.";
    }

    private static String notAligned(String address, String arn) {
        return "The address '" + address + "' does not align with the given ARN '" + arn + "'.";
    }

    @Test
    void v1SendEmail_sourceArnThatIsNotAnIdentityOfTheRegion_returnsInvalidParameterValue() {
        for (String arn : new String[] {"not-an-arn", SNS_ARN, CONFIGURATION_SET_ARN, OTHER_REGION_ARN}) {
            assertV1Error(sendEmail(ALICE).formParam("SourceArn", arn),
                    "InvalidParameterValue", notValid("From", arn));
        }
    }

    @Test
    void v1SendEmail_returnPathArnThatIsNotAnIdentity_returnsInvalidParameterValue() {
        assertV1Error(sendEmail(ALICE).formParam("ReturnPath", BOUNCE).formParam("ReturnPathArn", SNS_ARN),
                "InvalidParameterValue", notValid("Return Path", SNS_ARN));
    }

    @Test
    void v1SendEmail_sourceArnThatDoesNotCoverTheSource_returnsInvalidParameterValue() {
        assertV1Error(sendEmail(ALICE).formParam("SourceArn", OTHER_DOMAIN_ARN),
                "InvalidParameterValue", notAligned(ALICE, OTHER_DOMAIN_ARN));
    }

    @Test
    void v1SendEmail_unverifiedSourceWithItsOwnIdentityArn_returnsMessageRejectedNamingTheArn() {
        assertV1Error(sendEmail(ALICE).formParam("SourceArn", DOMAIN_ARN),
                "MessageRejected", NOT_VERIFIED + DOMAIN_ARN);
    }

    @Test
    void v1SendEmail_returnPathArnWithoutAReturnPath_isIgnored() {
        assertV1Error(sendEmail(ALICE).formParam("ReturnPathArn", FOREIGN_ARN),
                "MessageRejected", NOT_VERIFIED + ALICE);
    }

    @Test
    void v1SendEmail_verifiedSourceWithItsOwnIdentityArn_succeeds() {
        // Not probed: AWS was only asked with an unverified sender.
        verify(VERIFIED);

        sendEmail(VERIFIED)
            .formParam("SourceArn", "arn:aws:ses:us-east-1:" + ACCOUNT + ":identity/" + VERIFIED)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("SendEmailResponse.SendEmailResult.MessageId", notNullValue());
    }

    @Test
    void v1SendRawEmail_fromArnThatIsNotAnIdentity_returnsInvalidParameterValue() {
        assertV1Error(sendRawEmail(ALICE).formParam("FromArn", SNS_ARN),
                "InvalidParameterValue", notValid("From", SNS_ARN));
    }

    @Test
    void v1SendRawEmail_returnPathArnThatIsNotAnIdentity_isRefusedWithoutAReturnPath() {
        assertV1Error(sendRawEmail(ALICE).formParam("ReturnPathArn", SNS_ARN),
                "InvalidParameterValue", notValid("Return Path", SNS_ARN));
    }

    @Test
    void v1SendRawEmail_sourceArn_isNotCheckedAsAnIdentityArn() {
        assertV1Error(sendRawEmail(ALICE).formParam("SourceArn", SNS_ARN),
                "MessageRejected", NOT_VERIFIED + ALICE);
    }

    @Test
    void v2SendEmail_fromIdentityArnThatIsNotAnIdentity_returnsBadRequest() {
        for (String arn : new String[] {"not-an-arn", SNS_ARN}) {
            assertV2Error(sendEmailV2(ALICE, member("FromEmailAddressIdentityArn", arn)),
                    "BadRequestException", notValid("From", arn));
        }
    }

    @Test
    void v2SendEmail_fromIdentityArnThatDoesNotCoverTheFromAddress_returnsBadRequest() {
        assertV2Error(sendEmailV2(ALICE, member("FromEmailAddressIdentityArn", OTHER_DOMAIN_ARN)),
                "BadRequestException", notAligned(ALICE, OTHER_DOMAIN_ARN));
    }

    @Test
    void v2SendEmail_feedbackForwardingIdentityArnThatIsNotAnIdentity_returnsBadRequest() {
        // Not probed with a malformed value; the member is read like the v1 ReturnPathArn.
        assertV2Error(sendEmailV2(ALICE, member("FeedbackForwardingEmailAddress", BOUNCE)
                        + member("FeedbackForwardingEmailAddressIdentityArn", SNS_ARN)),
                "BadRequestException", notValid("Return Path", SNS_ARN));
    }

    @Test
    void v2SendEmail_unverifiedFromWithItsOwnIdentityArn_returnsMessageRejectedNamingTheArn() {
        // Not probed on v2; the v1 answer is shared.
        assertV2Error(sendEmailV2(ALICE, member("FromEmailAddressIdentityArn", DOMAIN_ARN)),
                "MessageRejected", NOT_VERIFIED + DOMAIN_ARN);
    }

    @Test
    void v2SendEmail_raw_fromIdentityArnThatIsNotAnIdentity_returnsBadRequest() {
        // Not probed on a v2 raw send; the member is read as on a simple send.
        assertV2Error(v2(AUTH_V2).body("""
                {
                    "FromEmailAddressIdentityArn": "%s",
                    "Destination": {"ToAddresses": ["to@example.com"]},
                    "Content": {"Raw": {"Data": "%s"}}
                }
                """.formatted(SNS_ARN, rawMessage(ALICE))),
                "BadRequestException", notValid("From", SNS_ARN));
    }
}
