package io.floci.aws.services.ses;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ses.model.Identity;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.testing.ThreadStates;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/**
 * Unit test for the extracted identity domain: store ownership, key validation, verification
 * (email and domain), listing, MAIL FROM, the CVET pending registration, identity tags, and the
 * find/save escape hatches the facade's notification flows rely on, and what SES does to an
 * identity's notification settings when it may not publish to a topic. The DKIM state machine moved
 * here too and keeps its behavioral coverage in the existing facade-level unit and integration
 * tests, which now exercise it through the delegation; pinned here are its creation-time surface
 * and the domain that VerifyDomainIdentity registers without Easy DKIM.
 */
class SesIdentityServiceTest {

    private static final String REGION = "us-east-1";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:feedback";
    private static final String OTHER_TOPIC = "arn:aws:sns:us-east-1:000000000000:other-feedback";
    private static final Predicate<String> ANY_TOPIC = topic -> true;
    private static final Predicate<String> NO_TOPIC = topic -> false;
    private SesIdentityService service;

    @BeforeEach
    void setUp() {
        service = new SesIdentityService(new InMemoryStorage<>(), null, Clock.systemUTC());
    }

    @Test
    void verifyEmailIdentity_createsOnce_returnsExistingOnRepeat() {
        Identity first = service.verifyEmailIdentity("alice@example.com", REGION);
        assertEquals("EmailAddress", first.getIdentityType());
        first.setVerificationStatus("Success");
        service.save(first, REGION);
        Identity second = service.verifyEmailIdentity("alice@example.com", REGION);
        assertEquals("Success", second.getVerificationStatus());
    }

    @Test
    void verifyEmailIdentity_rejectsBlankAndWhitespace() {
        AwsException blank = assertThrows(AwsException.class,
                () -> service.verifyEmailIdentity(" ", REGION));
        assertEquals("Email address is required.", blank.getMessage());
        AwsException padded = assertThrows(AwsException.class,
                () -> service.verifyEmailIdentity(" alice@example.com", REGION));
        assertEquals("Email address must not contain leading or trailing whitespace.",
                padded.getMessage());
    }

    @Test
    void verifyDomainIdentity_startsNoEasyDkim() {
        Identity domain = service.verifyDomainIdentity("example.com", REGION);
        assertEquals("Domain", domain.getIdentityType());
        assertEquals("Pending", domain.getVerificationStatus());
        assertFalse(domain.isDkimEnabled());
        assertEquals("NotStarted", domain.getDkimVerificationStatus());
        assertEquals(List.of(), domain.getDkimTokens());
        assertEquals("AWS_SES", domain.getDkimSigningAttributesOrigin());
        assertEquals("RSA_1024_BIT", domain.getDkimNextSigningKeyLength());
        assertNull(domain.getDkimCurrentSigningKeyLength());
        assertNull(domain.getDkimLastKeyGenerationTimestamp());
    }

    @Test
    void verifyDomainIdentity_staysWithoutEasyDkimAcrossReadsAndRepeats() {
        service.verifyDomainIdentity("example.com", REGION);

        Identity read = service.getIdentityVerificationAttributes("example.com", REGION);
        assertEquals("NotStarted", read.getDkimVerificationStatus());
        assertEquals(List.of(), read.getDkimTokens());
        assertEquals(List.of(), service.verifyDomainIdentity("example.com", REGION).getDkimTokens());
    }

    @Test
    void verifyDomainIdentity_withoutEasyDkimSurvivesStorage() throws Exception {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        Identity domain = service.verifyDomainIdentity("example.com", REGION);

        Identity stored = mapper.readValue(mapper.writeValueAsString(domain), Identity.class);

        assertTrue(SesIdentityService.easyDkimNotStarted(stored));
        assertNull(stored.getDkimCurrentSigningKeyLength());
    }

    @ParameterizedTest
    @MethodSource("dkimToggles")
    void setDkimAttributes_refusesADomainWithoutEasyDkim(String identity, boolean enabled) {
        service.verifyDomainIdentity("example.com", REGION);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.setDkimAttributes(identity, enabled, REGION));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("Domain <example.com> is not verified for DKIM signing.", refused.getMessage());
        assertFalse(service.getIdentityVerificationAttributes("example.com", REGION).isDkimEnabled());
    }

    static Stream<Arguments> dkimToggles() {
        return Stream.of(
                Arguments.of("example.com", true),
                Arguments.of("example.com", false),
                Arguments.of("alice@example.com", true),
                Arguments.of("alice@example.com", false));
    }

    @Test
    void setDkimAttributes_refusesAnAddressUnderADomainWithoutEasyDkimThatIsAnIdentityItself() {
        service.verifyDomainIdentity("example.com", REGION);
        service.verifyEmailIdentity("alice@example.com", REGION);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.setDkimAttributes("alice@example.com", true, REGION));

        assertEquals("Domain <example.com> is not verified for DKIM signing.", refused.getMessage());
    }

    @Test
    void verifyDomainDkim_startsEasyDkimOnADomainWithoutIt() {
        service.verifyDomainIdentity("example.com", REGION);

        List<String> tokens = service.verifyDomainDkim("example.com", REGION);

        assertEquals(3, tokens.size());
        assertEquals(tokens, service.verifyDomainDkim("example.com", REGION));
        Identity domain = service.getIdentityVerificationAttributes("example.com", REGION);
        assertEquals("Pending", domain.getDkimVerificationStatus());
        assertEquals(tokens, domain.getDkimTokens());
        assertFalse(SesIdentityService.easyDkimNotStarted(domain));
        assertTrue(domain.isDkimEnabled());
        assertEquals("RSA_2048_BIT", domain.getDkimNextSigningKeyLength());
        assertEquals("RSA_2048_BIT", domain.getDkimCurrentSigningKeyLength());

        service.setDkimAttributes("example.com", false, REGION);
        assertFalse(service.getIdentityVerificationAttributes("example.com", REGION).isDkimEnabled());
        service.setDkimAttributes("example.com", true, REGION);
        assertTrue(service.getIdentityVerificationAttributes("example.com", REGION).isDkimEnabled());
        assertDoesNotThrow(() -> service.setDkimAttributes("alice@example.com", true, REGION));
    }

    @ParameterizedTest
    @MethodSource("easyDkimStartKeyLengths")
    void putDkimSigningAttributes_awsSes_startsEasyDkimOnADomainWithoutIt(String requested, String expected) {
        service.verifyDomainIdentity("example.com", REGION);

        SesIdentityService.DkimSigningResult result =
                service.putDkimSigningAttributes("example.com", "AWS_SES", null, requested, REGION);

        assertEquals(3, result.dkimTokens().size());
        Identity domain = service.getIdentityVerificationAttributes("example.com", REGION);
        assertTrue(domain.isDkimEnabled());
        assertEquals("Pending", domain.getDkimVerificationStatus());
        assertEquals(expected, domain.getDkimNextSigningKeyLength());
        assertEquals(expected, domain.getDkimCurrentSigningKeyLength());
        assertDoesNotThrow(() -> service.setDkimAttributes("example.com", false, REGION));
    }

    static Stream<Arguments> easyDkimStartKeyLengths() {
        return Stream.of(
                Arguments.of(null, "RSA_2048_BIT"),
                Arguments.of("RSA_2048_BIT", "RSA_2048_BIT"),
                Arguments.of("RSA_1024_BIT", "RSA_1024_BIT"));
    }

    @Test
    void putDkimSigningAttributes_external_letsADomainWithoutEasyDkimToggleSigning() {
        service.verifyDomainIdentity("example.com", REGION);

        service.putDkimSigningAttributes("example.com", "EXTERNAL", "selector", null, REGION);

        Identity domain = service.getIdentityVerificationAttributes("example.com", REGION);
        assertFalse(SesIdentityService.easyDkimNotStarted(domain));
        assertDoesNotThrow(() -> service.setDkimAttributes("example.com", true, REGION));
        assertTrue(service.getIdentityVerificationAttributes("example.com", REGION).isDkimEnabled());
    }

    @Test
    void aDomainStoredWithTokensBeforeKeepsThemAndItsToggle() {
        Identity legacy = new Identity("legacy.example.com", "Domain");
        legacy.setVerificationStatus("Pending");
        legacy.setDkimEnabled(true);
        legacy.setDkimTokens(List.of("token-one", "token-two", "token-three"));
        service.save(legacy, REGION);

        service.setDkimAttributes("legacy.example.com", false, REGION);

        Identity read = service.getIdentityVerificationAttributes("legacy.example.com", REGION);
        assertFalse(read.isDkimEnabled());
        assertEquals(List.of("token-one", "token-two", "token-three"), read.getDkimTokens());
        assertEquals(read.getDkimTokens(), service.verifyDomainDkim("legacy.example.com", REGION));
    }

    @Test
    void aDomainStoredBeforeTokensExistedGetsThemOnARead() {
        Identity legacy = new Identity("older.example.com", "Domain");
        legacy.setVerificationStatus("Pending");
        service.save(legacy, REGION);

        Identity read = service.getIdentityVerificationAttributes("older.example.com", REGION);

        assertEquals(3, read.getDkimTokens().size());
        assertEquals("Pending", read.getDkimVerificationStatus());
    }

    @Test
    void setDkimAttributes_unknownIdentity_namesTheDomain() {
        AwsException domain = assertThrows(AwsException.class,
                () -> service.setDkimAttributes("ghost.example.com", true, REGION));
        assertEquals("Domain ghost.example.com is not verified for DKIM signing.", domain.getMessage());
        AwsException address = assertThrows(AwsException.class,
                () -> service.setDkimAttributes("alice@ghost.example.com", true, REGION));
        assertEquals("Domain ghost.example.com is not verified for DKIM signing.", address.getMessage());
    }

    @Test
    void listIdentities_filtersByType_andRegion() {
        service.verifyEmailIdentity("alice@example.com", REGION);
        service.save(new Identity("example.com", "Domain"), REGION);
        service.verifyEmailIdentity("other@example.com", "eu-west-1");
        assertEquals(List.of("alice@example.com", "example.com"),
                service.listIdentities(null, REGION).stream().map(Identity::getIdentity).toList());
        assertEquals(List.of("example.com"),
                service.listIdentities("Domain", REGION).stream().map(Identity::getIdentity).toList());
    }

    @Test
    void getVerifiedEmailAddresses_onlySuccessfulEmails() {
        Identity verified = service.verifyEmailIdentity("alice@example.com", REGION);
        verified.setVerificationStatus("Success");
        service.save(verified, REGION);
        service.markPendingEmailIdentity("pending@example.com", REGION);
        Identity domain = new Identity("example.com", "Domain");
        domain.setVerificationStatus("Success");
        service.save(domain, REGION);
        assertEquals(List.of("alice@example.com"), service.getVerifiedEmailAddresses(REGION));
    }

    @Test
    void delete_removesTheRecord() {
        service.verifyEmailIdentity("alice@example.com", REGION);
        service.delete("alice@example.com", REGION);
        assertTrue(service.find("alice@example.com", REGION).isEmpty());
    }

    @Test
    void setMailFromDomain_setClearAndValidate() {
        service.verifyEmailIdentity("alice@example.com", REGION);
        service.setMailFromDomain("alice@example.com", "mail.example.com", "RejectMessage", REGION);
        Identity attrs = service.getMailFromAttributes("alice@example.com", REGION);
        assertEquals("mail.example.com", attrs.getMailFromDomain());
        assertEquals("Success", attrs.getMailFromDomainStatus());
        assertEquals("RejectMessage", attrs.getBehaviorOnMxFailure());

        service.setMailFromDomain("alice@example.com", "", null, REGION);
        attrs = service.getMailFromAttributes("alice@example.com", REGION);
        assertEquals(null, attrs.getMailFromDomain());
        assertEquals("UseDefaultValue", attrs.getBehaviorOnMxFailure());

        assertThrows(AwsException.class, () -> service.setMailFromDomain(
                "alice@example.com", "mail.example.com", "BadEnum", REGION));
        AwsException missing = assertThrows(AwsException.class, () -> service.setMailFromDomain(
                "ghost@example.com", "mail.example.com", null, REGION));
        assertEquals("Identity <ghost@example.com> does not exist.", missing.getMessage());
    }

    @Test
    void markPendingEmailIdentity_registersOnce_neverDowngrades() {
        Identity verified = service.verifyEmailIdentity("alice@example.com", REGION);
        verified.setVerificationStatus("Success");
        service.save(verified, REGION);
        service.markPendingEmailIdentity("alice@example.com", REGION);
        assertEquals("Success",
                service.find("alice@example.com", REGION).orElseThrow().getVerificationStatus());

        service.markPendingEmailIdentity("new@example.com", REGION);
        assertEquals("Pending",
                service.find("new@example.com", REGION).orElseThrow().getVerificationStatus());
    }

    @Test
    void createEmailIdentity_buildsTheCompleteRecordInOneWrite() {
        Identity created = service.createEmailIdentity("alice@example.com", "my-cs",
                List.of(new Tag("team", "floci")), REGION, () -> { });
        assertEquals("EmailAddress", created.getIdentityType());

        Identity stored = service.find("alice@example.com", REGION).orElseThrow();
        assertEquals("my-cs", stored.getConfigurationSetName());
        assertEquals(List.of("team"), stored.getTags().stream().map(Tag::key).toList());
    }

    @Test
    void createEmailIdentity_domain_getsDkimTokensAndNotStarted() {
        Identity created = service.createEmailIdentity("example.com", null, null, REGION, null);
        assertEquals("Domain", created.getIdentityType());
        assertEquals(3, created.getDkimTokens().size());
        assertEquals("NotStarted", created.getDkimVerificationStatus());
    }

    @Test
    void createEmailIdentity_duplicateThrows_withAwsGrammar() {
        service.createEmailIdentity("alice@example.com", null, null, REGION, null);
        AwsException e = assertThrows(AwsException.class,
                () -> service.createEmailIdentity("alice@example.com", null, null, REGION, null));
        // "already exist." is AWS's own grammar (probe-confirmed).
        assertEquals("Email identity alice@example.com already exist.", e.getMessage());
    }

    @Test
    void createEmailIdentity_failures_leaveNothingBehind() {
        assertThrows(AwsException.class, () -> service.createEmailIdentity(
                "alice@example.com", null, List.of(new Tag("", "v")), REGION, null));
        assertTrue(service.find("alice@example.com", REGION).isEmpty());

        AwsException configSetGone = new AwsException("ConfigurationSetDoesNotExist",
                "Configuration set <ghost> does not exist.", 400);
        AwsException e = assertThrows(AwsException.class, () -> service.createEmailIdentity(
                "alice@example.com", "ghost", null, REGION, () -> { throw configSetGone; }));
        assertEquals("ConfigurationSetDoesNotExist", e.getErrorCode());
        assertTrue(service.find("alice@example.com", REGION).isEmpty());
    }

    @Test
    void createEmailIdentity_alreadyExists_winsOverLaterChecks() {
        service.createEmailIdentity("alice@example.com", null, null, REGION, null);
        // Existing identity beats both invalid tags and a failing configuration-set check,
        // preserving the wire-visible validation order.
        AwsException e = assertThrows(AwsException.class, () -> service.createEmailIdentity(
                "alice@example.com", "ghost", List.of(new Tag("", "v")), REGION,
                () -> { throw new AwsException("ConfigurationSetDoesNotExist", "boom", 400); }));
        assertEquals("AlreadyExistsException", e.getErrorCode());
    }

    /** Counts put calls so the single-write guarantee is asserted, not inferred. */
    private static final class CountingStorage extends InMemoryStorage<String, Identity> {
        final AtomicInteger puts = new AtomicInteger();

        @Override
        public void put(String key, Identity value) {
            puts.incrementAndGet();
            super.put(key, value);
        }
    }

    @Test
    void createEmailIdentity_persistsWithExactlyOneWrite() {
        CountingStorage store = new CountingStorage();
        SesIdentityService counted = new SesIdentityService(store, null, Clock.systemUTC());
        counted.createEmailIdentity("alice@example.com", "my-cs",
                List.of(new Tag("team", "floci")), REGION, () -> { });
        assertEquals(1, store.puts.get());
    }

    @Test
    void createEmailIdentity_concurrentDuplicate_loserGetsAlreadyExists() throws Exception {
        CountingStorage store = new CountingStorage();
        SesIdentityService counted = new SesIdentityService(store, null, Clock.systemUTC());
        CountDownLatch insideLock = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        AtomicReference<Throwable> secondFailure = new AtomicReference<>();

        // The configuration-set callback runs inside the creation lock, so it gives the test a
        // deterministic point where the first create holds the lock after its AlreadyExists check.
        Thread first = new Thread(() -> {
            try {
                counted.createEmailIdentity("alice@example.com", "my-cs", null, REGION, () -> {
                    insideLock.countDown();
                    try {
                        proceed.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            } catch (Throwable t) {
                firstFailure.set(t);
            }
        });
        first.start();

        Thread second = new Thread(() -> {
            try {
                counted.createEmailIdentity("alice@example.com", null, null, REGION, null);
            } catch (Throwable t) {
                secondFailure.set(t);
            }
        });
        // Every wait is bounded and proceed is always released, so a locking regression fails the
        // test instead of wedging the suite.
        try {
            assertTrue(insideLock.await(5, TimeUnit.SECONDS), "first create never entered the lock");
            second.start();
            // The second create must park on the creation lock before the first is released; a
            // TERMINATED second thread means it completed without contending, i.e. the lock is gone.
            assertNotEquals(Thread.State.TERMINATED, ThreadStates.awaitState(second, ThreadStates.PARKED_OR_DONE,
                    Duration.ofSeconds(5), "second create"),
                    "second create finished without blocking on the creation lock");
        } finally {
            proceed.countDown();
        }
        first.join(TimeUnit.SECONDS.toMillis(5));
        second.join(TimeUnit.SECONDS.toMillis(5));
        assertTrue(!first.isAlive() && !second.isAlive(), "creates did not finish in time");

        assertEquals(null, firstFailure.get());
        AwsException e = (AwsException) secondFailure.get();
        assertEquals("AlreadyExistsException", e.getErrorCode());
        assertEquals(1, store.puts.get());
        assertEquals("my-cs",
                counted.find("alice@example.com", REGION).orElseThrow().getConfigurationSetName());
    }

    @Test
    void verifyEmailIdentity_contendsWithCreate_neverClobbersTheFullRecord() throws Exception {
        CountingStorage store = new CountingStorage();
        SesIdentityService counted = new SesIdentityService(store, null, Clock.systemUTC());
        CountDownLatch insideLock = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        AtomicReference<Identity> verifyResult = new AtomicReference<>();

        Thread creator = new Thread(() -> counted.createEmailIdentity(
                "alice@example.com", "my-cs", List.of(new Tag("team", "floci")), REGION, () -> {
                    insideLock.countDown();
                    try {
                        proceed.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
        creator.start();

        Thread verifier = new Thread(() ->
                verifyResult.set(counted.verifyEmailIdentity("alice@example.com", REGION)));
        try {
            assertTrue(insideLock.await(5, TimeUnit.SECONDS), "create never entered the lock");
            verifier.start();
            // The v1 verify path takes the same creation lock, so it must park here rather than
            // overwrite the in-flight create with a bare identity (the lost-update it used to allow).
            assertNotEquals(Thread.State.TERMINATED, ThreadStates.awaitState(verifier, ThreadStates.PARKED_OR_DONE,
                    Duration.ofSeconds(5), "verify"),
                    "verify finished without contending on the creation lock");
        } finally {
            proceed.countDown();
        }
        creator.join(TimeUnit.SECONDS.toMillis(5));
        verifier.join(TimeUnit.SECONDS.toMillis(5));
        assertTrue(!creator.isAlive() && !verifier.isAlive(), "threads did not finish in time");

        // Verify returned the creator's record instead of replacing it; nothing was lost.
        assertEquals("my-cs", verifyResult.get().getConfigurationSetName());
        assertEquals(1, store.puts.get());
        assertEquals("my-cs",
                counted.find("alice@example.com", REGION).orElseThrow().getConfigurationSetName());
    }

    @Test
    void createEmailIdentity_whitespace_keepsFieldSpecificWording() {
        assertEquals("Email address must not contain leading or trailing whitespace.",
                assertThrows(AwsException.class, () -> create(" alice@example.com")).getMessage());
        assertEquals("Domain must not contain leading or trailing whitespace.",
                assertThrows(AwsException.class, () -> create(" example.com")).getMessage());
        assertTrue(service.listIdentities(null, REGION).isEmpty());
    }

    private void create(String identity) {
        service.createEmailIdentity(identity, null, null, REGION, null);
    }

    @Test
    void setIdentityNotificationTopic_refusesATopicSesCannotPublishToAndKeepsTheStoredOne() {
        service.verifyEmailIdentity("alice@example.com", REGION);
        service.setIdentityNotificationTopic("alice@example.com", "Bounce", TOPIC, REGION, ANY_TOPIC);

        AwsException e = assertThrows(AwsException.class, () -> service.setIdentityNotificationTopic(
                "alice@example.com", "Bounce", OTHER_TOPIC, REGION, NO_TOPIC));

        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertEquals("SNS topic " + OTHER_TOPIC + " is invalid.", e.getMessage());
        assertEquals(400, e.getHttpStatus());
        Identity identity = service.find("alice@example.com", REGION).orElseThrow();
        assertEquals(TOPIC, identity.getNotificationAttributes().get("BounceTopic"));
    }

    @ParameterizedTest
    @MethodSource("emptyTopics")
    void setIdentityNotificationTopic_refusesAnEmptyTopicInsteadOfClearing(String empty) {
        service.verifyEmailIdentity("alice@example.com", REGION);
        service.setIdentityNotificationTopic("alice@example.com", "Bounce", TOPIC, REGION, ANY_TOPIC);

        AwsException e = assertThrows(AwsException.class, () -> service.setIdentityNotificationTopic(
                "alice@example.com", "Bounce", empty, REGION, ANY_TOPIC));

        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertEquals("SNS topic cannot be empty.", e.getMessage());
        Identity identity = service.find("alice@example.com", REGION).orElseThrow();
        assertEquals(TOPIC, identity.getNotificationAttributes().get("BounceTopic"));
    }

    static Stream<String> emptyTopics() {
        return Stream.of("", "   ");
    }

    @Test
    void setIdentityNotificationTopic_clearsWhenTheTopicIsAbsent() {
        service.verifyEmailIdentity("alice@example.com", REGION);
        service.setIdentityNotificationTopic("alice@example.com", "Bounce", TOPIC, REGION, ANY_TOPIC);

        service.setIdentityNotificationTopic("alice@example.com", "Bounce", null, REGION, NO_TOPIC);

        Identity identity = service.find("alice@example.com", REGION).orElseThrow();
        assertFalse(identity.getNotificationAttributes().containsKey("BounceTopic"));
    }

    @Test
    void setIdentityNotificationTopic_reportsTheMissingMembersTogether() {
        AwsException both = assertThrows(AwsException.class, () -> service.setIdentityNotificationTopic(
                null, null, TOPIC, REGION, NO_TOPIC));
        assertEquals("ValidationError", both.getErrorCode());
        assertEquals("2 validation errors detected: Value at 'identity' failed to satisfy constraint: "
                + "Member must not be null; Value at 'notificationType' failed to satisfy constraint: "
                + "Member must not be null", both.getMessage());

        AwsException emptyType = assertThrows(AwsException.class, () -> service.setIdentityNotificationTopic(
                "alice@example.com", "", TOPIC, REGION, NO_TOPIC));
        assertEquals("1 validation error detected: Value at 'notificationType' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [Bounce, Complaint, Delivery]", emptyType.getMessage());
    }

    @ParameterizedTest
    @MethodSource("malformedIdentities")
    void setIdentityNotificationTopic_refusesAMalformedIdentityBeforeTheTopic(String malformed) {
        AwsException e = assertThrows(AwsException.class, () -> service.setIdentityNotificationTopic(
                malformed, "Bounce", TOPIC, REGION, NO_TOPIC));

        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertEquals("Identity " + malformed
                + " is invalid. Must be a valid email address or domain or identity ARN.", e.getMessage());
    }

    static Stream<String> malformedIdentities() {
        return Stream.of("", " alice@example.com", "alice@example.com ");
    }

    @Test
    void setIdentityNotificationTopic_checksTheTypeThenTheTopicThenTheIdentity() {
        AwsException type = assertThrows(AwsException.class, () -> service.setIdentityNotificationTopic(
                "nobody@example.com", "Bogus", TOPIC, REGION, NO_TOPIC));
        assertEquals("ValidationError", type.getErrorCode());
        assertEquals("1 validation error detected: Value at 'notificationType' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [Bounce, Complaint, Delivery]", type.getMessage());

        AwsException topic = assertThrows(AwsException.class, () -> service.setIdentityNotificationTopic(
                "nobody@example.com", "Bounce", TOPIC, REGION, NO_TOPIC));
        assertEquals("SNS topic " + TOPIC + " is invalid.", topic.getMessage());

        AwsException identity = assertThrows(AwsException.class, () -> service.setIdentityNotificationTopic(
                "nobody@example.com", "Bounce", TOPIC, REGION, ANY_TOPIC));
        assertEquals("InvalidParameterValue", identity.getErrorCode());
        assertEquals("Identity nobody@example.com is invalid. Must be a verified email address or domain.",
                identity.getMessage());
    }

    @Test
    void aRefusedTopicIsTakenOutOfEveryBounceAndComplaintSettingThatNamesIt() {
        service.verifyEmailIdentity("alice@example.com", REGION);
        for (String type : List.of("Bounce", "Complaint", "Delivery")) {
            service.setIdentityNotificationTopic("alice@example.com", type, TOPIC, REGION, ANY_TOPIC);
        }
        service.setFeedbackForwardingEnabled("alice@example.com", false, REGION);

        service.dropRefusedNotificationTopic("alice@example.com", TOPIC, REGION);

        Identity identity = service.find("alice@example.com", REGION).orElseThrow();
        assertFalse(identity.getNotificationAttributes().containsKey("BounceTopic"));
        assertFalse(identity.getNotificationAttributes().containsKey("ComplaintTopic"));
        assertEquals(TOPIC, identity.getNotificationAttributes().get("DeliveryTopic"));
        assertTrue(identity.isFeedbackForwardingEnabled());
    }

    @Test
    void aSettingNamingAnotherTopicIsKept() {
        service.verifyEmailIdentity("alice@example.com", REGION);
        service.setIdentityNotificationTopic("alice@example.com", "Bounce", TOPIC, REGION, ANY_TOPIC);
        service.setIdentityNotificationTopic("alice@example.com", "Complaint", OTHER_TOPIC, REGION, ANY_TOPIC);

        service.dropRefusedNotificationTopic("alice@example.com", TOPIC, REGION);

        Identity identity = service.find("alice@example.com", REGION).orElseThrow();
        assertFalse(identity.getNotificationAttributes().containsKey("BounceTopic"));
        assertEquals(OTHER_TOPIC, identity.getNotificationAttributes().get("ComplaintTopic"));
    }

    @Test
    void aTopicNamedOnlyForDeliveriesStaysConfigured() {
        service.verifyEmailIdentity("alice@example.com", REGION);
        service.setIdentityNotificationTopic("alice@example.com", "Delivery", TOPIC, REGION, ANY_TOPIC);
        service.setFeedbackForwardingEnabled("alice@example.com", false, REGION);

        service.dropRefusedNotificationTopic("alice@example.com", TOPIC, REGION);

        Identity identity = service.find("alice@example.com", REGION).orElseThrow();
        assertEquals(TOPIC, identity.getNotificationAttributes().get("DeliveryTopic"));
        assertFalse(identity.isFeedbackForwardingEnabled());
    }

    @Test
    void aTopicSetAgainSinceTheRefusalIsKept() {
        service.verifyEmailIdentity("alice@example.com", REGION);
        service.setIdentityNotificationTopic("alice@example.com", "Bounce", OTHER_TOPIC, REGION, ANY_TOPIC);
        service.setFeedbackForwardingEnabled("alice@example.com", false, REGION);

        service.dropRefusedNotificationTopic("alice@example.com", TOPIC, REGION);

        Identity identity = service.find("alice@example.com", REGION).orElseThrow();
        assertEquals(OTHER_TOPIC, identity.getNotificationAttributes().get("BounceTopic"));
        assertFalse(identity.isFeedbackForwardingEnabled());
    }

    static Stream<Arguments> notificationSettings() {
        return Stream.of(
                Arguments.of("a topic",
                        (Consumer<SesIdentityService>) identities -> identities.setIdentityNotificationTopic(
                                "alice@example.com", "Bounce", OTHER_TOPIC, REGION, ANY_TOPIC),
                        (Predicate<Identity>) identity ->
                                OTHER_TOPIC.equals(identity.getNotificationAttributes().get("BounceTopic"))),
                Arguments.of("feedback forwarding",
                        (Consumer<SesIdentityService>) identities -> identities.setFeedbackForwardingEnabled(
                                "alice@example.com", false, REGION),
                        (Predicate<Identity>) identity -> !identity.isFeedbackForwardingEnabled()),
                Arguments.of("headers in notifications",
                        (Consumer<SesIdentityService>) identities -> identities.setHeadersInNotificationsEnabled(
                                "alice@example.com", "Bounce", true, REGION),
                        (Predicate<Identity>) identity ->
                                Boolean.TRUE.equals(identity.getHeadersInNotificationsEnabled().get("Bounce"))));
    }

    @ParameterizedTest(name = "setting {0}")
    @MethodSource("notificationSettings")
    void aNotificationSettingWaitsWhileSesDropsARefusedTopic(String setting, Consumer<SesIdentityService> change,
                                                             Predicate<Identity> applied) throws Exception {
        InMemoryStorage<String, Identity> store = Mockito.spy(new InMemoryStorage<String, Identity>());
        SesIdentityService parked = new SesIdentityService(store, null, Clock.systemUTC());
        parked.verifyEmailIdentity("alice@example.com", REGION);
        parked.setIdentityNotificationTopic("alice@example.com", "Bounce", TOPIC, REGION, ANY_TOPIC);
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // The removal parks right after reading the identity, before writing it back.
        doAnswer(invocation -> {
            Object identity = invocation.callRealMethod();
            read.countDown();
            release.await(2, TimeUnit.SECONDS);
            return identity;
        }).doCallRealMethod().when(store).get(anyString());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> drop = pool.submit(() ->
                    parked.dropRefusedNotificationTopic("alice@example.com", TOPIC, REGION));
            assertTrue(read.await(2, TimeUnit.SECONDS), "the removal must reach its read of the identity");
            AtomicReference<Thread> settingThread = new AtomicReference<>();
            Future<?> set = pool.submit(() -> {
                settingThread.set(Thread.currentThread());
                change.accept(parked);
            });
            awaitBlockedOrDone(settingThread, set);
            assertFalse(set.isDone(), "setting " + setting + " did not wait for the removal");

            release.countDown();
            drop.get(2, TimeUnit.SECONDS);
            set.get(2, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertTrue(applied.test(parked.find("alice@example.com", REGION).orElseThrow()),
                "setting " + setting + " was lost");
    }

    @Test
    void tags_lifecycle_andNotFoundMessage() {
        service.verifyEmailIdentity("alice@example.com", REGION);
        service.tag("alice@example.com", REGION, List.of(new Tag("team", "floci")));
        assertEquals(1, service.listTags("alice@example.com", REGION).size());

        service.tag("alice@example.com", REGION, List.of(new Tag("env", "dev")));
        service.untag("alice@example.com", REGION, List.of("team"));
        assertEquals(List.of("env"),
                service.listTags("alice@example.com", REGION).stream().map(Tag::key).toList());

        AwsException e = assertThrows(AwsException.class,
                () -> service.listTags("ghost@example.com", REGION));
        assertEquals("No EmailIdentity present with name: ghost@example.com", e.getMessage());
    }
}
