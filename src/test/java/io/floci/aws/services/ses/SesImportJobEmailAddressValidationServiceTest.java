package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.ses.SesImportJobService.ConfidenceThreshold;
import io.floci.aws.services.ses.SesImportJobService.EmailAddressValidation;
import io.floci.aws.services.ses.SesMailboxValidation.Verdict;
import io.floci.aws.services.ses.model.ImportJob;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Unit test for the {@code EmailAddressValidation} of a contact list import: what CreateImportJob refuses, what a job
 * keeps of it, and which records an import with validation enabled leaves out. The worker runs inline, so a job is
 * terminal by the time create returns, and the suppression and contact services are real ones over in-memory stores.
 */
class SesImportJobEmailAddressValidationServiceTest {

    private static final String REGION = "eu-west-3";
    private static final String ACCOUNT = "000000000000";
    private static final String LIST = "newsletter";
    private static final String VALIDATION = "importDestination.contactListDestination.emailAddressValidation";
    // Floci rates an address LOW or HIGH and never MEDIUM: LOW in a reserved domain and for the mailbox
    // simulator's suppression list address, HIGH in any other domain.
    private static final String DELIVERABLE = "alice@floci.io";
    private static final String SUPPRESSED = "bob@floci.io";
    private static final String RESERVED_DOMAIN = "carol@example.com";
    private static final String NO_MAILBOX = "suppressionlist@simulator.amazonses.com";

    private final Map<String, String> sources = new HashMap<>();
    private SesSuppressionService suppressionService;
    private SesContactService contactService;
    private SesImportJobService service;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC);
        suppressionService = new SesSuppressionService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>());
        contactService = new SesContactService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                mock(SesConfigurationSetService.class), clock);
        contactService.createContactList(LIST, null, List.of(), null, null, REGION);
        suppressionService.putSuppressedDestination(REGION, SUPPRESSED, "COMPLAINT");
        sources.put("contacts.csv", String.join("\n", "emailAddress", DELIVERABLE, SUPPRESSED, RESERVED_DOMAIN,
                NO_MAILBOX, ""));
        service = new SesImportJobService(new InMemoryStorage<>(), suppressionService, contactService,
                JacksonConfig.jsonMapperBuilder()
                        .findAndAddModules()
                        .build(), clock, Runnable::run,
                (bucket, key, account) -> new S3Service.ObjectRead(new S3Object(),
                        new ByteArrayInputStream(sources.get(key).getBytes(StandardCharsets.UTF_8))));
    }

    private ImportJob importContacts(String action, EmailAddressValidation validation) {
        ImportJob job = service.createContactListImportJob(REGION, ACCOUNT, "s3://imports/contacts.csv", "CSV", LIST,
                action, validation);
        return service.getImportJob(REGION, job.getJobId());
    }

    private boolean isContact(String emailAddress) {
        try {
            contactService.getContact(LIST, emailAddress, REGION);
            return true;
        } catch (AwsException e) {
            assertEquals("NotFoundException", e.getErrorCode());
            return false;
        }
    }

    // ──────────────────────────── Records ────────────────────────────

    @Test
    void enabled_leavesOutSuppressedAndLowConfidenceAddressesAsFailedRecords() {
        ImportJob job = importContacts("PUT", new EmailAddressValidation("ENABLED", null));

        assertEquals(ImportJob.STATUS_COMPLETED, job.getJobStatus());
        assertEquals(4, job.getProcessedRecordsCount());
        assertEquals(3, job.getFailedRecordsCount());
        assertNull(job.getErrorMessage());
        assertTrue(isContact(DELIVERABLE));
        assertFalse(isContact(SUPPRESSED));
        assertFalse(isContact(RESERVED_DOMAIN));
        assertFalse(isContact(NO_MAILBOX));
    }

    @ParameterizedTest
    @ValueSource(strings = {"HIGH", "MEDIUM", "MANAGED"})
    void enabled_everyThresholdImportsTheHighConfidenceAddressOnly(String threshold) {
        ImportJob job = importContacts("PUT", new EmailAddressValidation("ENABLED", threshold));

        assertEquals(3, job.getFailedRecordsCount());
        assertEquals(threshold, job.getConfidenceVerdictThreshold());
        assertTrue(isContact(DELIVERABLE));
        assertFalse(isContact(RESERVED_DOMAIN));
    }

    // No address gets a MEDIUM verdict from Floci, so an import cannot show where the thresholds differ.
    @Test
    void threshold_onlyHighLeavesOutAMediumConfidence() {
        assertFalse(ConfidenceThreshold.HIGH.imports(Verdict.MEDIUM));
        assertTrue(ConfidenceThreshold.MEDIUM.imports(Verdict.MEDIUM));
        assertTrue(ConfidenceThreshold.MANAGED.imports(Verdict.MEDIUM));
        for (ConfidenceThreshold threshold : ConfidenceThreshold.values()) {
            assertFalse(threshold.imports(Verdict.LOW));
            assertTrue(threshold.imports(Verdict.HIGH));
        }
    }

    @Test
    void enabled_keepsTheContactAlreadyInTheListUnderARefusedAddress() {
        contactService.createContact(LIST, SUPPRESSED, null, true, "{\"Plan\":\"old\"}", null, REGION);
        contactService.createContact(LIST, RESERVED_DOMAIN, null, true, "{\"Plan\":\"old\"}", null, REGION);
        sources.put("contacts.csv", """
                emailAddress,unsubscribeAll,attributesData
                %s,false,"{""Plan"":""new""}"
                %s,false,"{""Plan"":""new""}"
                """.formatted(SUPPRESSED, RESERVED_DOMAIN));

        ImportJob job = importContacts("PUT", new EmailAddressValidation("ENABLED", null));

        assertEquals(2, job.getFailedRecordsCount());
        for (String emailAddress : List.of(SUPPRESSED, RESERVED_DOMAIN)) {
            assertEquals("{\"Plan\":\"old\"}",
                    contactService.getContact(LIST, emailAddress, REGION).contact().getAttributesData());
            assertTrue(contactService.getContact(LIST, emailAddress, REGION).contact().isUnsubscribeAll());
        }
    }

    // Not observed on SES: the contact service takes these rows as written, so the suppression list has to be
    // asked for the address inside them, the one the confidence is rated on.
    @ParameterizedTest
    @ValueSource(strings = {"Bob<bob@floci.io>", "<bob@floci.io>"})
    void enabled_leavesOutASuppressedAddressWrittenWithADisplayNameOrAngleBrackets(String row) {
        sources.put("contacts.csv", "emailAddress\n" + row + "\n");

        ImportJob job = importContacts("PUT", new EmailAddressValidation("ENABLED", null));

        assertEquals(1, job.getProcessedRecordsCount());
        assertEquals(1, job.getFailedRecordsCount());
        assertFalse(isContact(row));
        assertFalse(isContact(SUPPRESSED));
    }

    @Test
    void disabled_importsWhatValidationWouldLeaveOut() {
        ImportJob job = importContacts("PUT", new EmailAddressValidation("DISABLED", "HIGH"));

        assertEquals(4, job.getProcessedRecordsCount());
        assertEquals(0, job.getFailedRecordsCount());
        assertEquals("DISABLED", job.getEmailAddressValidationStatus());
        assertEquals("HIGH", job.getConfidenceVerdictThreshold());
        assertTrue(isContact(SUPPRESSED));
        assertTrue(isContact(RESERVED_DOMAIN));
        assertTrue(isContact(NO_MAILBOX));
    }

    // ──────────────────────────── The stored job ────────────────────────────

    @Test
    void create_storesManagedForAThresholdTheRequestLeavesOut() {
        assertEquals("MANAGED",
                importContacts("PUT", new EmailAddressValidation("ENABLED", null)).getConfidenceVerdictThreshold());
        // Not observed on SES, which was only asked for an enabled validation: Floci answers the same default.
        assertEquals("MANAGED",
                importContacts("PUT", new EmailAddressValidation("DISABLED", null)).getConfidenceVerdictThreshold());
    }

    @Test
    void create_withoutTheMember_storesNeitherAndValidatesNothing() {
        ImportJob job = importContacts("PUT", null);

        assertNull(job.getEmailAddressValidationStatus());
        assertNull(job.getConfidenceVerdictThreshold());
        assertEquals(0, job.getFailedRecordsCount());
        assertTrue(isContact(SUPPRESSED));
    }

    // ──────────────────────────── Request rules ────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"ENABLED", "DISABLED"})
    void create_refusesTheMemberWithDeleteBeforeItLooksUpTheList(String status) {
        AwsException e = assertThrows(AwsException.class,
                () -> service.createContactListImportJob(REGION, ACCOUNT, "s3://imports/contacts.csv", "CSV",
                        "missing", "DELETE", new EmailAddressValidation(status, null)));

        assertEquals("BadRequestException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("EmailAddressValidation is supported only when ContactListImportAction is PUT.", e.getMessage());
        assertTrue(service.listImportJobs(REGION, null).isEmpty());
    }

    @Test
    void create_reportsTheModelsConstraintsBeforeThePutOnlyRule() {
        assertRefused("1 validation error detected: Value at '" + VALIDATION + ".status' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [ENABLED, DISABLED]",
                "s3://imports/contacts.csv", "CSV", "DELETE", new EmailAddressValidation("enabled", null));
    }

    @Test
    void create_withPut_looksUpTheListAfterTheMembersConstraints() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.createContactListImportJob(REGION, ACCOUNT, "s3://imports/contacts.csv", "CSV",
                        "missing", "PUT", new EmailAddressValidation("ENABLED", null)));

        assertEquals("NotFoundException", e.getErrorCode());
        assertEquals("ContactList <missing> doesn't exist", e.getMessage());
    }

    @Test
    void create_statusIsRequired() {
        assertRefused("1 validation error detected: Value at '" + VALIDATION + ".status' failed to satisfy constraint: "
                        + "Member must not be null",
                "s3://imports/contacts.csv", "CSV", "PUT", new EmailAddressValidation(null, null));
    }

    @Test
    void create_checksTheThresholdOfADisabledValidation() {
        assertRefused("1 validation error detected: Value at '" + VALIDATION + ".confidenceVerdictThreshold' failed to"
                        + " satisfy constraint: Member must satisfy enum value set: [HIGH, MEDIUM, MANAGED]",
                "s3://imports/contacts.csv", "CSV", "PUT", new EmailAddressValidation("DISABLED", "LOW"));
    }

    @Test
    void create_reportsEveryBrokenConstraintDestinationFirst() {
        assertRefused("5 validation errors detected: "
                        + "Value at 'importDestination.contactListDestination.contactListImportAction' failed to"
                        + " satisfy constraint: Member must satisfy enum value set: [DELETE, PUT]; "
                        + "Value at '" + VALIDATION + ".confidenceVerdictThreshold' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [HIGH, MEDIUM, MANAGED]; "
                        + "Value at '" + VALIDATION + ".status' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [ENABLED, DISABLED]; "
                        + "Value at 'importDataSource.s3Url' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: ^s3:\\/\\/([^\\/]+)\\/(.*?([^\\/]+)\\/?)$; "
                        + "Value at 'importDataSource.dataFormat' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [CSV, JSON]",
                "https://imports/contacts.csv", "XML", "UPSERT", new EmailAddressValidation("", "managed"));
    }

    @Test
    void create_suppressionListJobReportsItsActionWithTheSource() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.createSuppressionListImportJob(REGION, ACCOUNT, "s3://imports", "CSV", "UPSERT"));

        assertEquals("BadRequestException", e.getErrorCode());
        assertEquals("2 validation errors detected: "
                + "Value at 'importDestination.suppressionListDestination.suppressionListImportAction' failed to"
                + " satisfy constraint: Member must satisfy enum value set: [DELETE, PUT]; "
                + "Value at 'importDataSource.s3Url' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: ^s3:\\/\\/([^\\/]+)\\/(.*?([^\\/]+)\\/?)$",
                e.getMessage());
    }

    private void assertRefused(String message, String s3Url, String dataFormat, String action,
                               EmailAddressValidation validation) {
        AwsException e = assertThrows(AwsException.class,
                () -> service.createContactListImportJob(REGION, ACCOUNT, s3Url, dataFormat, LIST, action,
                        validation));
        assertEquals("BadRequestException", e.getErrorCode());
        assertEquals(message, e.getMessage());
        assertTrue(service.listImportJobs(REGION, null).isEmpty());
    }
}
