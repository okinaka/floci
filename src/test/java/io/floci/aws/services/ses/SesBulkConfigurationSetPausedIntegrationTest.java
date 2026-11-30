package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.floci.aws.services.ses.SesV1Requests.query;
import static io.floci.aws.services.ses.SesV2Requests.post;
import static io.floci.aws.services.ses.SesV2Requests.v2;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;

/**
 * Where a paused configuration set is refused on a bulk send (probe-confirmed on v2 SendBulkEmail
 * and v1 SendBulkTemplatedEmail): after the sender check, so an unverified sender is answered
 * first. An unknown set is still refused ahead of the sender.
 */
@QuarkusTest
class SesBulkConfigurationSetPausedIntegrationTest {

    private static final String CS = "bulk-paused-set";
    private static final String VERIFIED = "bulk-paused-set-verified@floci.test";
    private static final String UNVERIFIED = "bulk-paused-set-unverified@floci.test";
    private static final String NOT_VERIFIED = "Email address is not verified.";
    private static final String PAUSED = "Sending is paused for configuration set " + CS;

    @BeforeEach
    void pauseConfigurationSet() {
        post("/v2/email/identities", "{\"EmailIdentity\":\"" + VERIFIED + "\"}");
        post("/v2/email/configuration-sets", "{\"ConfigurationSetName\":\"" + CS + "\"}")
            .statusCode(200);
        v2()
            .body("{\"SendingEnabled\":false}")
        .when()
            .put("/v2/email/configuration-sets/" + CS + "/sending")
        .then()
            .statusCode(200);
    }

    @AfterEach
    void deleteConfigurationSet() {
        v2()
        .when()
            .delete("/v2/email/configuration-sets/" + CS)
        .then()
            .statusCode(200);
    }

    @Test
    void sendBulkEmail_unverifiedSender_isRejectedBeforeThePause() {
        sendBulkEmail(UNVERIFIED, CS)
            .statusCode(400)
            .body("__type", equalTo("MessageRejected"))
            .body("message", startsWith(NOT_VERIFIED));
    }

    @Test
    void sendBulkEmail_verifiedSender_isRefusedByThePause() {
        sendBulkEmail(VERIFIED, CS)
            .statusCode(400)
            .body("__type", equalTo("SendingPausedException"))
            .body("message", equalTo(PAUSED));
    }

    @Test
    void sendBulkEmail_unknownSetAndUnverifiedSender_isRefusedForTheSet() {
        sendBulkEmail(UNVERIFIED, "bulk-paused-set-missing")
            .statusCode(404)
            .body("__type", equalTo("NotFoundException"));
    }

    @Test
    void sendBulkTemplatedEmail_unverifiedSender_isRejectedBeforeThePause() {
        sendBulkTemplatedEmail(UNVERIFIED, CS)
            .statusCode(400)
            .body(containsString("<Code>MessageRejected</Code>"))
            .body(containsString(NOT_VERIFIED));
    }

    @Test
    void sendBulkTemplatedEmail_verifiedSender_isRefusedByThePause() {
        sendBulkTemplatedEmail(VERIFIED, CS)
            .statusCode(400)
            .body(containsString("<Code>ConfigurationSetSendingPausedException</Code>"))
            .body(containsString("<Message>" + PAUSED + "</Message>"));
    }

    @Test
    void sendBulkTemplatedEmail_unknownSetAndUnverifiedSender_isRefusedForTheSet() {
        sendBulkTemplatedEmail(UNVERIFIED, "bulk-paused-set-missing")
            .statusCode(400)
            .body(containsString("<Code>ConfigurationSetDoesNotExist</Code>"));
    }

    private static ValidatableResponse sendBulkEmail(String sender, String configurationSet) {
        return post("/v2/email/outbound-bulk-emails", """
                {"FromEmailAddress": "%s", "ConfigurationSetName": "%s",
                 "DefaultContent": {"Template": {"TemplateContent": {"Subject": "s", "Text": "t"}}},
                 "BulkEmailEntries": [{"Destination": {"ToAddresses": ["bob@example.com"]}}]}
                """.formatted(sender, configurationSet));
    }

    private static ValidatableResponse sendBulkTemplatedEmail(String sender, String configurationSet) {
        return query("SendBulkTemplatedEmail")
            .formParam("Source", sender)
            .formParam("ConfigurationSetName", configurationSet)
            .formParam("Template", "any-template")
            .formParam("DefaultTemplateData", "{}")
            .formParam("Destinations.member.1.Destination.ToAddresses.member.1", "bob@example.com")
        .when()
            .post("/")
        .then();
    }
}
