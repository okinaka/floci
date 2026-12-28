package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.Contact;
import software.amazon.awssdk.services.sesv2.model.CreateContactListRequest;
import software.amazon.awssdk.services.sesv2.model.CreateEmailIdentityRequest;
import software.amazon.awssdk.services.sesv2.model.DefaultContactSubscriptionStatus;
import software.amazon.awssdk.services.sesv2.model.DeleteContactListRequest;
import software.amazon.awssdk.services.sesv2.model.DeleteEmailIdentityRequest;
import software.amazon.awssdk.services.sesv2.model.FeatureStatus;
import software.amazon.awssdk.services.sesv2.model.GetContactRequest;
import software.amazon.awssdk.services.sesv2.model.GetContactResponse;
import software.amazon.awssdk.services.sesv2.model.ListContactsRequest;
import software.amazon.awssdk.services.sesv2.model.PutAccountVdmAttributesRequest;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;
import software.amazon.awssdk.services.sesv2.model.SubscriptionStatus;
import software.amazon.awssdk.services.sesv2.model.Topic;
import software.amazon.awssdk.services.sesv2.model.UpdateContactRequest;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

// Runs as its own account, so its contact list and VDM attributes leave every other test's alone.
@DisplayName("SES v2 temporary contact")
@ResourceLock("ses-account")
class SesTemporaryContactTest {

    private static final String ACCOUNT_ID = "777788881111";
    private static final String LIST = "compat-temporary-list";
    private static final String SENDER = "compat-temporary@example.com";
    private static final String RECIPIENT = "alice@example.com";

    private static SesV2Client sesV2;

    @BeforeAll
    static void setup() {
        assumeFalse(TestFixtures.isRealAws(), "Uses an emulator account picked by the access key");
        sesV2 = TestFixtures.sesV2Client(ACCOUNT_ID);
        deleteResources();
        setVdm(FeatureStatus.ENABLED);
        sesV2.createEmailIdentity(CreateEmailIdentityRequest.builder().emailIdentity(SENDER).build());
        sesV2.createContactList(CreateContactListRequest.builder().contactListName(LIST)
                .topics(Topic.builder().topicName("receipts").displayName("Receipts")
                        .defaultSubscriptionStatus(SubscriptionStatus.OPT_IN)
                        .subscriptionManagement(FeatureStatus.DISABLED).build())
                .build());
    }

    @AfterAll
    static void cleanup() {
        if (sesV2 != null) {
            deleteResources();
            setVdm(FeatureStatus.DISABLED);
            sesV2.close();
        }
    }

    private static void deleteResources() {
        quietly(() -> sesV2.deleteContactList(DeleteContactListRequest.builder().contactListName(LIST).build()));
        quietly(() -> sesV2.deleteEmailIdentity(DeleteEmailIdentityRequest.builder().emailIdentity(SENDER).build()));
    }

    private static void setVdm(FeatureStatus status) {
        sesV2.putAccountVdmAttributes(PutAccountVdmAttributesRequest.builder()
                .vdmAttributes(vdm -> vdm.vdmEnabled(status)
                        .dashboardAttributes(dashboard -> dashboard.engagementMetrics(status)))
                .build());
    }

    private static void quietly(Runnable call) {
        try {
            call.run();
        } catch (Exception ignored) {
            // Absent on a clean run; a resource left by an interrupted run is the only other case.
        }
    }

    @Test
    @DisplayName("A send with a DISABLED topic records a contact that expires after 60 days until it is set to INHERIT")
    void sendRecordsAContactWithAnExpiryTime() {
        sesV2.sendEmail(SendEmailRequest.builder().fromEmailAddress(SENDER)
                .destination(destination -> destination.toAddresses(RECIPIENT))
                .content(content -> content.simple(simple -> simple.subject(subject -> subject.data("Receipt"))
                        .body(body -> body.html(html -> html.data("<p>Thank you</p>")))))
                .listManagementOptions(options -> options.contactListName(LIST).topicName("receipts"))
                .build());

        GetContactResponse recorded = getContact();
        assertThat(recorded.defaultSubscriptionStatus()).isEqualTo(DefaultContactSubscriptionStatus.OPT_OUT);
        assertThat(Duration.between(recorded.createdTimestamp(), recorded.contactExpiryTime()))
                .isEqualTo(Duration.ofDays(60));
        List<Contact> listed = sesV2.listContacts(ListContactsRequest.builder().contactListName(LIST).build())
                .contacts();
        assertThat(listed).extracting(Contact::contactExpiryTime).containsExactly(recorded.contactExpiryTime());

        sesV2.updateContact(UpdateContactRequest.builder().contactListName(LIST).emailAddress(RECIPIENT)
                .defaultSubscriptionStatus(DefaultContactSubscriptionStatus.INHERIT).build());

        assertThat(getContact().contactExpiryTime()).isNull();
    }

    private static GetContactResponse getContact() {
        return sesV2.getContact(GetContactRequest.builder().contactListName(LIST).emailAddress(RECIPIENT).build());
    }
}
