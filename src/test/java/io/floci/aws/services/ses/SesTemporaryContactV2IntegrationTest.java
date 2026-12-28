package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.floci.aws.services.ses.SesV2Requests.post;
import static io.floci.aws.services.ses.SesV2Requests.v2;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code ContactExpiryTime} from the send that sets it to the update that clears it. Runs in its own region,
 * as VDM attributes and the one contact list are per region. The shapes are those of real SES (probed in
 * us-east-1 on 2026-12-28).
 */
@QuarkusTest
class SesTemporaryContactV2IntegrationTest {

    private static final String AUTH = SesV2Requests.authFor("eu-south-1");
    private static final String FROM = "temporary-sender@example.com";
    private static final String LISTS = "/v2/email/contact-lists";
    private static final String CONTACTS = LISTS + "/temporary-list/contacts";
    private static final String SETS = "/v2/email/configuration-sets";
    private static final double SIXTY_DAYS = 60 * 24 * 60 * 60;

    @BeforeEach
    void createResources() {
        vdm("ENABLED");
        post(AUTH, "/v2/email/identities", "{\"EmailIdentity\":\"" + FROM + "\"}").statusCode(200);
        post(AUTH, LISTS, "{\"ContactListName\":\"temporary-list\",\"Topics\":["
                + "{\"TopicName\":\"receipts\",\"DisplayName\":\"r\",\"DefaultSubscriptionStatus\":\"OPT_IN\","
                + "\"SubscriptionManagement\":\"DISABLED\"},"
                + "{\"TopicName\":\"news\",\"DisplayName\":\"n\",\"DefaultSubscriptionStatus\":\"OPT_IN\"}]}")
                .statusCode(200);
        post(AUTH, SETS, "{\"ConfigurationSetName\":\"temporary-cs\","
                + "\"VdmOptions\":{\"DashboardOptions\":{\"EngagementMetrics\":\"ENABLED\"}},"
                + "\"ContactListOptions\":{\"ListManagementOptions\":{\"ContactListName\":\"temporary-list\","
                + "\"TopicName\":\"receipts\"}}}").statusCode(200);
    }

    @AfterEach
    void cleanUp() {
        v2(AUTH).when().delete(SETS + "/temporary-cs");
        v2(AUTH).when().delete(LISTS + "/temporary-list");
        v2(AUTH).when().delete("/v2/email/identities/" + FROM);
        vdm("DISABLED");
    }

    @Test
    void sendEmail_recordsATemporaryContactThatAnOptInKeeps() {
        sendV2("alice@example.com", ",\"ListManagementOptions\":{\"ContactListName\":\"temporary-list\","
                + "\"TopicName\":\"receipts\"}", "\"Html\":{\"Data\":\"<p>Hello</p>\"}");

        ValidatableResponse stored = contact("alice@example.com")
                .body("DefaultSubscriptionStatus", equalTo("OPT_OUT"))
                .body("TopicPreferences", empty()).body("TopicDefaultPreferences", empty());
        double created = stored.extract().jsonPath().getDouble("CreatedTimestamp");
        double expiry = stored.extract().jsonPath().getDouble("ContactExpiryTime");
        assertEquals(created + SIXTY_DAYS, expiry, 0.0001);
        ValidatableResponse listed = listed("{}").body("Contacts.EmailAddress", contains("alice@example.com"));
        assertEquals(expiry, listed.extract().jsonPath().getDouble("Contacts[0].ContactExpiryTime"), 0.0001);
        listed(expiryFilter("EXISTS")).body("Contacts.EmailAddress", contains("alice@example.com"));
        listed(expiryFilter("NOT_EXISTS")).body("Contacts", empty());

        v2(AUTH).body("{\"TopicPreferences\":[{\"TopicName\":\"news\",\"SubscriptionStatus\":\"OPT_IN\"}]}")
                .when().put(CONTACTS + "/alice@example.com").then().statusCode(200);

        contact("alice@example.com").body("$", hasKey("ContactExpiryTime"))
                .body("ContactExpiryTime", nullValue());
        listed("{}").body("Contacts[0]", hasKey("ContactExpiryTime"))
                .body("Contacts[0].ContactExpiryTime", nullValue());
        listed(expiryFilter("EXISTS")).body("Contacts", empty());
    }

    @Test
    void configurationSet_recordsTheRecipientOfV1AndV2SendsAlike() {
        given().header("Authorization", AUTH).formParam("Action", "SendEmail").formParam("Version", "2010-12-01")
                .formParam("Source", FROM).formParam("Destination.ToAddresses.member.1", "v1@example.com")
                .formParam("Message.Subject.Data", "s").formParam("Message.Body.Html.Data", "<p>Hello</p>")
                .formParam("ConfigurationSetName", "temporary-cs")
                .when().post("/").then().statusCode(200);
        sendV2("v2@example.com", ",\"ConfigurationSetName\":\"temporary-cs\"", "\"Html\":{\"Data\":\"<p>x</p>\"}");
        sendV2("text@example.com", ",\"ConfigurationSetName\":\"temporary-cs\"", "\"Text\":{\"Data\":\"x\"}");

        listed("{}").body("Contacts.EmailAddress", contains("v1@example.com", "v2@example.com"))
                .body("Contacts[0]", hasEntry("DefaultSubscriptionStatus", "OPT_OUT"));
    }

    private static void sendV2(String to, String members, String body) {
        post(AUTH, "/v2/email/outbound-emails", "{\"FromEmailAddress\":\"" + FROM
                + "\",\"Destination\":{\"ToAddresses\":[\"" + to + "\"]},\"Content\":{\"Simple\":{\"Subject\":"
                + "{\"Data\":\"s\"},\"Body\":{" + body + "}}}" + members + "}").statusCode(200);
    }

    private static ValidatableResponse contact(String address) {
        return v2(AUTH).when().get(CONTACTS + "/" + address).then().statusCode(200);
    }

    private static ValidatableResponse listed(String body) {
        return post(AUTH, CONTACTS + "/list", body).statusCode(200);
    }

    private static String expiryFilter(String operator) {
        return "{\"Filter\":{\"AttributeFilter\":{\"LogicalOperator\":\"AND\",\"FilterGroups\":[{"
                + "\"LogicalOperator\":\"AND\",\"Expressions\":[{\"ExistenceExpression\":{\"AttributeName\":"
                + "\"ses:contactExpiryTime\",\"Operator\":\"" + operator + "\"}}]}]}}}";
    }

    private static void vdm(String enabled) {
        v2(AUTH).body("{\"VdmAttributes\":{\"VdmEnabled\":\"" + enabled
                + "\",\"DashboardAttributes\":{\"EngagementMetrics\":\"" + enabled + "\"}}}")
                .when().put("/v2/email/account/vdm").then().statusCode(200);
    }
}
