package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ses.SesContactService.ContactFilter;
import io.floci.aws.services.ses.mime.SesTestSignature;
import io.floci.aws.services.ses.model.AccountVdmAttributes;
import io.floci.aws.services.ses.model.BulkEmailEntry;
import io.floci.aws.services.ses.model.BulkEmailEntryResult;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.ConfigurationSetListManagementOptions;
import io.floci.aws.services.ses.model.Contact;
import io.floci.aws.services.ses.model.ContactListOptions;
import io.floci.aws.services.ses.model.DashboardOptions;
import io.floci.aws.services.ses.model.EmailContent;
import io.floci.aws.services.ses.model.ListManagementOptions;
import io.floci.aws.services.ses.model.SendBulkEmailRequest;
import io.floci.aws.services.ses.model.SendEmailRequest;
import io.floci.aws.services.ses.model.Topic;
import io.floci.aws.services.ses.model.TopicPreference;
import io.floci.aws.services.ses.model.VdmOptions;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.StartGate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The contacts SES records by itself when an email is sent with a topic whose SubscriptionManagement is
 * DISABLED. Unless a comment says otherwise, every expected answer was probed against real SES in us-east-1
 * on 2026-12-28.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SesTemporaryContactTest {

    private static final String REGION = "us-east-1";
    private static final String LIST = "shop";
    private static final String FROM = "from@example.com";
    private static final String TO = "alice@example.com";
    private static final String HTML = "<p>Hello</p>";
    private static final Duration LIFETIME = Duration.ofDays(60);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    private final MutableClock clock = new MutableClock();
    private SesServiceTestBuilder builder;
    private SesService service;
    private SesContactService contacts;

    @BeforeEach
    void setUp() {
        builder = SesServiceTestBuilder.create().clock(clock);
        service = builder.build();
        contacts = builder.contactService();
        builder.identityService().verifyEmailIdentity(FROM, REGION);
        vdm(true, true);
        createList();
        // Off the whole second, which AFTER treats differently.
        clock.advance(Duration.ofMillis(500));
    }

    static Stream<Arguments> recordedSends() {
        return Stream.of(
                Arguments.of("html", html()),
                Arguments.of("text and html", new EmailContent.Simple("s", "text", HTML, List.of())),
                Arguments.of("raw html", raw("Content-Type: text/html\r\n\r\n" + HTML)),
                // Not probed.
                Arguments.of("inline template", new EmailContent.InlineTemplate("s", null, HTML, null, List.of())));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("recordedSends")
    void deliveredHtmlEmail_recordsItsRecipientForSixtyDays(String name, EmailContent content) {
        configurationSet("cs", null);

        send(TO, content, "cs", null);

        Contact contact = contact();
        assertEquals("OPT_OUT", contact.getDefaultSubscriptionStatus());
        assertEquals(List.of(), contact.getTopicPreferences());
        assertFalse(contact.isUnsubscribeAll());
        assertEquals(contact.getCreatedTimestamp(), contact.getLastUpdatedTimestamp());
        assertEquals(contact.getCreatedTimestamp().plus(LIFETIME), contact.getContactExpiryTime());
    }

    @Test
    void displayName_isLeftOutOfTheRecordedAddress() {
        send("Alice <" + TO + ">");

        assertEquals(TO, contact().getEmailAddress());
    }

    static Stream<Arguments> unrecordedContents() {
        return Stream.of(
                Arguments.of("text only", new EmailContent.Simple("s", "text", null, List.of())),
                Arguments.of("raw text only", raw("Content-Type: text/plain\r\n\r\ntext")),
                // Not probed: an HTML file is not the HTML content of the email.
                Arguments.of("raw html attachment", raw("Content-Type: text/html\r\n"
                        + "Content-Disposition: attachment; filename=\"a.html\"\r\n\r\n" + HTML)),
                // Not probed: SES documents that it records only what it delivers.
                Arguments.of("rejected", new EmailContent.Simple("s", null, SesTestSignature.value(), List.of())));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unrecordedContents")
    void otherContent_recordsNobody(String name, EmailContent content) {
        send(TO, content, null, receipts());

        assertNobodyRecorded();
    }

    @ParameterizedTest
    @ValueSource(strings = {"success@simulator.amazonses.com", "success+x@simulator.amazonses.com",
            "bounce@simulator.amazonses.com", "Alice <ooto@simulator.amazonses.com>"})
    void mailboxSimulator_isNotRecorded(String address) {
        send(address);

        assertNobodyRecorded();
    }

    // Not probed: SES documents both conditions.
    @Test
    void severalOrSuppressedRecipients_areNotRecorded() {
        service.sendEmail(SendEmailRequest.builder().source(FROM).toAddresses(List.of(TO))
                .bccAddresses(List.of("bob@example.com")).listManagement(receipts()).region(REGION)
                .content(html()).build());
        builder.suppressionService().putSuppressedDestination(REGION, TO, "BOUNCE");
        send(TO);

        assertNobodyRecorded();
    }

    @Test
    void bulkEmail_isNotRecorded() {
        configurationSet("cs", null);

        List<BulkEmailEntryResult> results = service.sendBulkEmail(SendBulkEmailRequest.builder().source(FROM)
                .configurationSetName("cs").region(REGION)
                .defaultContent(new EmailContent.InlineTemplate("s", null, HTML, null, List.of()))
                .entries(List.of(new BulkEmailEntry(List.of(TO), null, null, null, null, null))).build());

        assertEquals(BulkEmailEntryResult.Status.SUCCESS, results.getFirst().getStatus());
        assertNobodyRecorded();
    }

    @ParameterizedTest(name = "account VDM {0}, engagement {1}, configuration set {2}")
    @MethodSource("engagementSettings")
    void engagementTracking_isTheConfigurationSetsAndOtherwiseTheAccounts(boolean vdm, boolean engagement,
                                                                         String override, boolean recorded) {
        vdm(vdm, engagement);
        configurationSet("cs", override);

        send(TO, html(), "cs", null);

        assertEquals(recorded, !contacts.listContacts(LIST, REGION).contacts().isEmpty());
    }

    // Only the two overrides of an account with VDM on and engagement off were probed; the rest is documented.
    static Stream<Arguments> engagementSettings() {
        return Stream.of(
                Arguments.of(true, false, "ENABLED", true),
                Arguments.of(true, false, "DISABLED", false),
                Arguments.of(true, true, null, true),
                Arguments.of(true, true, "DISABLED", false),
                Arguments.of(true, false, null, false),
                Arguments.of(false, true, null, false),
                Arguments.of(false, false, "ENABLED", false));
    }

    @Test
    void accountWithoutVdmAttributes_recordsNobody() {
        SesServiceTestBuilder fresh = SesServiceTestBuilder.create();
        SesService untouched = fresh.build();
        fresh.identityService().verifyEmailIdentity(FROM, REGION);
        fresh.contactService().createContactList(LIST, null, topics(), List.of(), null, REGION);

        untouched.sendEmail(request(TO, html(), null, receipts()));

        assertTrue(fresh.contactStore().scan(key -> true).isEmpty());
    }

    @Test
    void managedTopicOrNoTopic_createsAContactThatIsKept() {
        send(TO, html(), null, new ListManagementOptions(LIST, "news"));
        send("bob@example.com", html(), null, new ListManagementOptions(LIST, null));

        List<Contact> listed = contacts.listContacts(LIST, REGION).contacts();
        assertEquals(2, listed.size());
        listed.forEach(contact -> assertNull(contact.getContactExpiryTime()));
    }

    @Test
    void contactAlreadyOnTheList_isLeftAsItIs() {
        contacts.createContact(LIST, TO, List.of(), false, null, null, REGION);
        send("bob@example.com");
        Contact temporary = contact("bob@example.com");

        send(TO);
        send("bob@example.com");

        assertNull(contact().getContactExpiryTime());
        assertEquals("INHERIT", contact().effectiveDefaultSubscriptionStatus());
        assertEquals(temporary.getContactExpiryTime(), contact("bob@example.com").getContactExpiryTime());
        assertEquals(temporary.getLastUpdatedTimestamp(), contact("bob@example.com").getLastUpdatedTimestamp());
        AwsException e = assertThrows(AwsException.class,
                () -> contacts.createContact(LIST, "bob@example.com", null, null, null, null, REGION));
        assertEquals("AlreadyExistsException", e.getErrorCode());
    }

    static Stream<Arguments> updates() {
        return Stream.of(
                Arguments.of("INHERIT", null, "INHERIT", false, false),
                Arguments.of("opt in", preference("news", "OPT_IN"), null, false, false),
                Arguments.of("opt in and unsubscribe all", preference("news", "OPT_IN"), null, true, false),
                Arguments.of("opt in to the DISABLED topic", preference("receipts", "OPT_IN"), null, false, false),
                Arguments.of("nothing", null, null, false, true),
                Arguments.of("OPT_OUT again", null, "OPT_OUT", false, true),
                Arguments.of("opt out of a topic", preference("news", "OPT_OUT"), null, false, true),
                Arguments.of("unsubscribe all", null, null, true, true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("updates")
    void updateContact_clearsTheExpiryTimeOnlyWhenTheContactIsWanted(
            String name, List<TopicPreference> preferences, String status, boolean unsubscribeAll, boolean kept) {
        send(TO);
        Instant expiry = contact().getContactExpiryTime();

        contacts.updateContact(LIST, TO, preferences, preferences != null, unsubscribeAll, "{\"a\":1}", status, REGION);

        assertEquals(kept ? expiry : null, contact().getContactExpiryTime());
    }

    @Test
    void clearedExpiryTime_doesNotComeBack() {
        send(TO);
        contacts.updateContact(LIST, TO, null, false, null, null, "INHERIT", REGION);

        contacts.updateContact(LIST, TO, null, false, null, null, "OPT_OUT", REGION);
        send(TO);

        assertEquals("OPT_OUT", contact().getDefaultSubscriptionStatus());
        assertNull(contact().getContactExpiryTime());
    }

    // Neither was probed: SES documents imported contacts as permanent, and the link is Floci's own.
    @Test
    void importedContactIsKept_andTheUnsubscribeLinkLeavesTheExpiryTime() {
        send(TO);
        contacts.unsubscribeContact(LIST, TO, "news", REGION);
        contacts.unsubscribeContact(LIST, TO, null, REGION);
        assertNotNull(contact().getContactExpiryTime());

        contacts.replaceContact(LIST, TO, List.of(), false, null, REGION);
        assertNull(contact().getContactExpiryTime());
    }

    // The deletion itself was not probed, as it takes 60 days.
    @Test
    void contact_isGoneFromItsExpiryTimeOn() {
        send(TO);
        Contact contact = contact();
        assertFalse(contact.hasExpiredAt(contact.getContactExpiryTime().minusMillis(1)));
        assertTrue(contact.hasExpiredAt(contact.getContactExpiryTime()));

        clock.advance(LIFETIME.minusMinutes(1));
        assertNotNull(contact());
        clock.advance(Duration.ofMinutes(1));

        assertNobodyRecorded();
        assertEquals("", listed(existence("EXISTS")));
        for (Runnable operation : List.<Runnable>of(
                () -> contacts.getContact(LIST, TO, REGION),
                () -> contacts.updateContact(LIST, TO, null, false, null, null, null, REGION),
                () -> contacts.replaceContact(LIST, TO, null, null, null, REGION),
                () -> contacts.deleteContact(LIST, TO, REGION))) {
            AwsException e = assertThrows(AwsException.class, operation::run);
            assertEquals(TO + " doesn't exist in List.", e.getMessage());
        }
    }

    @Test
    void expiredContact_isReplacedByANewOne() {
        send(TO);
        clock.advance(LIFETIME);
        send(TO);
        assertEquals(contact().getCreatedTimestamp().plus(LIFETIME), contact().getContactExpiryTime());

        clock.advance(LIFETIME);
        send(TO, html(), null, new ListManagementOptions(LIST, "news"));
        assertEquals("INHERIT", contact().effectiveDefaultSubscriptionStatus());

        contacts.deleteContact(LIST, TO, REGION);
        send(TO);
        clock.advance(LIFETIME);
        contacts.unsubscribeContact(LIST, TO, null, REGION);
        assertNull(contact().getContactExpiryTime());

        contacts.deleteContact(LIST, TO, REGION);
        send(TO);
        clock.advance(LIFETIME);
        contacts.createContact(LIST, TO, null, null, null, null, REGION);
        assertNull(contact().getContactExpiryTime());
    }

    @Test
    void expiredContacts_leaveTheStoreWhenAnotherIsRecorded() {
        contacts.createContact(LIST, "bob@example.com", null, null, null, null, REGION);
        send(TO);
        clock.advance(LIFETIME);
        assertEquals(2, builder.contactStore().scan(key -> true).size());

        send("carol@example.com");

        assertEquals(List.of("bob@example.com", "carol@example.com"), builder.contactStore().scan(key -> true)
                .stream().map(Contact::getEmailAddress).sorted().toList());
    }

    @Test
    void listOrTopicDeletedDuringTheSend_recordsNobody() {
        contacts.recordTemporaryContact(new ListManagementOptions(LIST, "gone"), TO, REGION);
        contacts.deleteContactList(LIST, REGION);
        contacts.recordTemporaryContact(receipts(), TO, REGION);

        assertTrue(builder.contactStore().scan(key -> true).isEmpty());
    }

    @Test
    void contactCreatedDuringTheSend_isNotReplacedByATemporaryOne() throws InterruptedException {
        int addresses = 300;
        StartGate.Results<Integer> results = StartGate.runConcurrently(2, index -> {
            int created = 0;
            for (int i = 0; i < addresses; i++) {
                String address = "user" + i + "@example.com";
                if (index == 0) {
                    contacts.recordTemporaryContact(receipts(), address, REGION);
                } else {
                    created += created(address) ? 1 : 0;
                }
            }
            return created;
        });

        assertTrue(results.errors().isEmpty(), results.errors()::toString);
        List<Contact> listed = contacts.listContacts(LIST, REGION).contacts();
        assertEquals(addresses, listed.size());
        assertEquals(results.values().get(1),
                (int) listed.stream().filter(contact -> contact.getContactExpiryTime() == null).count());
    }

    @Test
    void attributeFilter_readsTheExpiryTimeToTheMillisecond() {
        contacts.createContact(LIST, "bob@example.com", null, null, null, null, REGION);
        send(TO);
        Instant expiry = contact().getContactExpiryTime();

        assertEquals(TO, listed(existence("EXISTS")));
        assertEquals("bob@example.com", listed(existence("NOT_EXISTS")));
        assertEquals("", listed(date("BEFORE", expiry)));
        assertEquals(TO, listed(date("BEFORE", expiry.plusMillis(1))));
        assertEquals("", listed(date("AFTER", expiry)));
        assertEquals(TO, listed(date("AFTER", expiry.minusMillis(1))));
    }

    @Test
    void storedContact_keepsItsExpiryTimeAndMayLackOne() {
        send(TO);
        Contact contact = contact();

        assertEquals(contact.getContactExpiryTime(),
                JSON.readValue(JSON.writeValueAsString(contact), Contact.class).getContactExpiryTime());
        assertNull(JSON.readValue("{\"EmailAddress\":\"" + TO + "\"}", Contact.class).getContactExpiryTime());
    }

    private void createList() {
        contacts.createContactList(LIST, null, topics(), List.of(), null, REGION);
    }

    private static List<Topic> topics() {
        Topic receipts = new Topic("receipts", "Receipts", "OPT_IN", null);
        receipts.setSubscriptionManagement("DISABLED");
        return List.of(receipts, new Topic("news", "News", "OPT_IN", null));
    }

    private void vdm(boolean enabled, boolean engagementMetrics) {
        builder.accountService().putAccountVdmAttributes(REGION,
                new AccountVdmAttributes(enabled, engagementMetrics, false));
    }

    private void configurationSet(String name, String engagementMetrics) {
        ConfigurationSet set = new ConfigurationSet(name);
        set.setContactListOptions(new ContactListOptions(false,
                new ConfigurationSetListManagementOptions(LIST, "receipts")));
        if (engagementMetrics != null) {
            DashboardOptions dashboard = new DashboardOptions();
            dashboard.setEngagementMetrics(engagementMetrics);
            VdmOptions vdm = new VdmOptions();
            vdm.setDashboardOptions(dashboard);
            set.setVdmOptions(vdm);
        }
        service.createConfigurationSet(set, REGION);
    }

    private void send(String to) {
        send(to, html(), null, receipts());
    }

    private void send(String to, EmailContent content, String configurationSet, ListManagementOptions options) {
        service.sendEmail(request(to, content, configurationSet, options));
    }

    private static SendEmailRequest request(String to, EmailContent content, String configurationSet,
                                            ListManagementOptions options) {
        return SendEmailRequest.builder().source(FROM).toAddresses(List.of(to)).content(content)
                .configurationSetName(configurationSet).listManagement(options).region(REGION).build();
    }

    private static ListManagementOptions receipts() {
        return new ListManagementOptions(LIST, "receipts");
    }

    private static EmailContent html() {
        return new EmailContent.Simple("s", null, HTML, List.of());
    }

    private static EmailContent raw(String contentTypeAndBody) {
        return new EmailContent.Raw("From: " + FROM + "\r\nTo: " + TO + "\r\nSubject: s\r\nMIME-Version: 1.0\r\n"
                + contentTypeAndBody);
    }

    private static List<TopicPreference> preference(String topicName, String status) {
        return List.of(new TopicPreference(topicName, status));
    }

    private Contact contact() {
        return contact(TO);
    }

    private Contact contact(String address) {
        return contacts.getContact(LIST, address, REGION).contact();
    }

    private boolean created(String address) {
        try {
            contacts.createContact(LIST, address, null, null, null, null, REGION);
            return true;
        } catch (AwsException e) {
            assertEquals("AlreadyExistsException", e.getErrorCode());
            return false;
        }
    }

    private void assertNobodyRecorded() {
        assertEquals(List.of(), contacts.listContacts(LIST, REGION).contacts());
    }

    private String listed(String condition) {
        SesContactAttributeFilter filter = SesContactAttributeFilter.parse(JSON.readTree(
                "{\"LogicalOperator\":\"AND\",\"FilterGroups\":[{\"LogicalOperator\":\"AND\",\"Expressions\":["
                        + condition + "]}]}"));
        return String.join(" ", contacts.listContacts(LIST, REGION, SesListPaging.V2_LIST_CONTACTS, null, null,
                new ContactFilter(null, null, filter), null).contacts().items().stream()
                .map(Contact::getEmailAddress).toList());
    }

    private static String existence(String operator) {
        return "{\"ExistenceExpression\":{\"AttributeName\":\"ses:contactExpiryTime\",\"Operator\":\"" + operator
                + "\"}}";
    }

    private static String date(String operator, Instant value) {
        return "{\"DateExpression\":{\"AttributeName\":\"ses:contactExpiryTime\",\"Operator\":\"" + operator
                + "\",\"Value\":" + BigDecimal.valueOf(value.toEpochMilli(), 3).toPlainString() + "}}";
    }
}
