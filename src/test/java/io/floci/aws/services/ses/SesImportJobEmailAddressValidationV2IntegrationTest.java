package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static io.floci.aws.services.ses.SesJobWaits.awaitImportJob;
import static io.floci.aws.services.ses.SesV2Requests.v2;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Integration tests for {@code EmailAddressValidation} on a contact list import, end to end through
 * {@code POST /v2/email/import-jobs}: the records an import with validation enabled leaves out, the member as
 * GetImportJob and ListImportJobs return it, and the request rules. Runs in a region of its own, since a region holds
 * one contact list and the suppression list is the account's.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SesImportJobEmailAddressValidationV2IntegrationTest {

    private static final String AUTH = SesV2Requests.authFor("us-east-2");
    private static final String BUCKET = "ses-import-validation-it";
    private static final String LIST = "import-validation-list";
    private static final String VALIDATION = "importDestination.contactListDestination.emailAddressValidation";
    // Floci rates an address LOW in a reserved domain and HIGH in any other.
    private static final String DELIVERABLE = "alice@floci.io";
    private static final String SUPPRESSED = "bob@floci.io";
    private static final String RESERVED_DOMAIN = "carol@example.com";

    private static String enabledJobId;

    @Test
    @Order(0)
    void setupBucketListSuppressedAddressAndSource() {
        given().when().put("/" + BUCKET).then().statusCode(200);
        v2(AUTH).body("{\"ContactListName\":\"%s\"}".formatted(LIST))
        .when().post("/v2/email/contact-lists").then().statusCode(200);
        v2(AUTH).body("{\"EmailAddress\":\"%s\",\"Reason\":\"BOUNCE\"}".formatted(SUPPRESSED))
        .when().put("/v2/email/suppression/addresses").then().statusCode(200);
        given().contentType("text/plain")
                .body(String.join("\n", "emailAddress", DELIVERABLE, SUPPRESSED, RESERVED_DOMAIN, ""))
        .when().put("/" + BUCKET + "/contacts.csv").then().statusCode(200);
    }

    @Test
    @Order(1)
    void enabled_leavesOutTheSuppressedAndTheLowConfidenceAddress() {
        enabledJobId = createJob("PUT", "\"EmailAddressValidation\":{\"Status\":\"ENABLED\"}");

        assertEquals("COMPLETED", awaitImportJob(AUTH, enabledJobId));
        given().header("Authorization", AUTH)
        .when().get("/v2/email/import-jobs/" + enabledJobId).then().statusCode(200)
                .body("ImportDestination.ContactListDestination.EmailAddressValidation.Status", equalTo("ENABLED"))
                .body("ImportDestination.ContactListDestination.EmailAddressValidation.ConfidenceVerdictThreshold",
                        equalTo("MANAGED"))
                .body("ProcessedRecordsCount", equalTo(3))
                .body("FailedRecordsCount", equalTo(2))
                .body("FailureInfo", nullValue());

        contact(DELIVERABLE).statusCode(200);
        contact(SUPPRESSED).statusCode(404);
        contact(RESERVED_DOMAIN).statusCode(404);
    }

    @Test
    @Order(2)
    void disabled_importsEveryAddressAndKeepsItsThreshold() {
        String jobId = createJob("PUT",
                "\"EmailAddressValidation\":{\"Status\":\"DISABLED\",\"ConfidenceVerdictThreshold\":\"HIGH\"}");

        assertEquals("COMPLETED", awaitImportJob(AUTH, jobId));
        given().header("Authorization", AUTH)
        .when().get("/v2/email/import-jobs/" + jobId).then().statusCode(200)
                .body("ImportDestination.ContactListDestination.EmailAddressValidation.Status", equalTo("DISABLED"))
                .body("ImportDestination.ContactListDestination.EmailAddressValidation.ConfidenceVerdictThreshold",
                        equalTo("HIGH"))
                .body("FailedRecordsCount", equalTo(0));

        contact(SUPPRESSED).statusCode(200);
        contact(RESERVED_DOMAIN).statusCode(200);
    }

    @Test
    @Order(3)
    void aNullMember_isAJobWithoutValidationThatAnswersItAsNull() {
        String jobId = createJob("PUT", "\"EmailAddressValidation\":null");

        assertEquals("COMPLETED", awaitImportJob(AUTH, jobId));
        given().header("Authorization", AUTH)
        .when().get("/v2/email/import-jobs/" + jobId).then().statusCode(200)
                .body("ImportDestination.ContactListDestination", hasKey("EmailAddressValidation"))
                .body("ImportDestination.ContactListDestination.EmailAddressValidation", nullValue())
                .body("FailedRecordsCount", equalTo(0));
    }

    @Test
    @Order(4)
    void listImportJobs_summariesCarryTheMember() {
        String summary = "ImportJobs.find { it.JobId == '" + enabledJobId + "' }.ImportDestination"
                + ".ContactListDestination.EmailAddressValidation";
        v2(AUTH)
        .when().post("/v2/email/import-jobs/list").then().statusCode(200)
                .body(summary + ".Status", equalTo("ENABLED"))
                .body(summary + ".ConfidenceVerdictThreshold", equalTo("MANAGED"));
    }

    @Test
    @Order(5)
    void createImportJob_refusesTheMemberWithDelete() {
        for (String status : new String[] {"ENABLED", "DISABLED"}) {
            v2(AUTH).body(request("s3://%s/contacts.csv".formatted(BUCKET), "CSV", "DELETE",
                            "\"EmailAddressValidation\":{\"Status\":\"%s\"}".formatted(status)))
            .when().post("/v2/email/import-jobs").then().statusCode(400)
                    .body("__type", equalTo("BadRequestException"))
                    .body("message",
                            equalTo("EmailAddressValidation is supported only when ContactListImportAction is PUT."));
        }
    }

    @Test
    @Order(6)
    void createImportJob_reportsTheMembersConstraintsWithTheOthers() {
        v2(AUTH).body(request("s3://%s/contacts.csv".formatted(BUCKET), "CSV", "PUT", "\"EmailAddressValidation\":{}"))
        .when().post("/v2/email/import-jobs").then().statusCode(400)
                .body("__type", equalTo("BadRequestException"))
                .body("message", equalTo("1 validation error detected: Value at '" + VALIDATION + ".status' failed to"
                        + " satisfy constraint: Member must not be null"));

        v2(AUTH).body(request("s3://" + BUCKET, "XML", "UPSERT",
                        "\"EmailAddressValidation\":{\"Status\":\"enabled\",\"ConfidenceVerdictThreshold\":\"LOW\"}"))
        .when().post("/v2/email/import-jobs").then().statusCode(400)
                .body("__type", equalTo("BadRequestException"))
                .body("message", containsString("5 validation errors detected: Value at"
                        + " 'importDestination.contactListDestination.contactListImportAction' failed"))
                .body("message", containsString("; Value at '" + VALIDATION + ".confidenceVerdictThreshold' failed to"
                        + " satisfy constraint: Member must satisfy enum value set: [HIGH, MEDIUM, MANAGED]; Value at '"
                        + VALIDATION + ".status' failed to satisfy constraint: Member must satisfy enum value set:"
                        + " [ENABLED, DISABLED]; Value at 'importDataSource.s3Url' failed"));
    }

    @Test
    @Order(7)
    void cleanup() {
        given().header("Authorization", AUTH)
        .when().delete("/v2/email/contact-lists/" + LIST).then().statusCode(200);
        given().header("Authorization", AUTH)
        .when().delete("/v2/email/suppression/addresses/" + SUPPRESSED).then().statusCode(200);
        given().when().delete("/" + BUCKET + "/contacts.csv").then().statusCode(204);
        given().when().delete("/" + BUCKET).then().statusCode(204);
    }

    private static String createJob(String action, String validationMember) {
        return v2(AUTH).body(request("s3://%s/contacts.csv".formatted(BUCKET), "CSV", action, validationMember))
        .when().post("/v2/email/import-jobs").then().statusCode(200)
                .extract().jsonPath().getString("JobId");
    }

    private static String request(String s3Url, String dataFormat, String action, String validationMember) {
        return """
                {"ImportDataSource":{"S3Url":"%s","DataFormat":"%s"},
                 "ImportDestination":{"ContactListDestination":{"ContactListName":"%s",
                   "ContactListImportAction":"%s",%s}}}
                """.formatted(s3Url, dataFormat, LIST, action, validationMember);
    }

    private static ValidatableResponse contact(String emailAddress) {
        return given().header("Authorization", AUTH)
                .when().get("/v2/email/contact-lists/" + LIST + "/contacts/" + emailAddress).then();
    }
}
