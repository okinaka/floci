package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ses.model.BulkEmailEntry;
import io.floci.aws.services.ses.model.EmailContent;
import io.floci.aws.services.ses.model.SendBulkEmailRequest;
import io.floci.aws.services.ses.model.SendEmailRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Where the send paths read an identity ARN member, and where they do not. The wording itself is
 * covered by {@code SesSendingIdentityArnTest}.
 */
class SesServiceIdentityArnTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ALICE = "alice@mail.example.com";
    private static final String BOUNCE = "bounce@mail.example.com";
    private static final String TO = "success@simulator.amazonses.com";
    private static final String DOMAIN_ARN = "arn:aws:ses:us-east-1:" + ACCOUNT + ":identity/mail.example.com";
    private static final String OTHER_DOMAIN_ARN =
            "arn:aws:ses:us-east-1:" + ACCOUNT + ":identity/mail-none.example.com";
    private static final String FOREIGN_ARN = "arn:aws:ses:us-east-1:222222222222:identity/example.org";
    private static final String NOT_VERIFIED =
            "Email address is not verified. The following identities failed the check in region US-EAST-1: ";
    private static final EmailContent.Simple SIMPLE = new EmailContent.Simple("Subject", "body", null, List.of());

    private SesService service;
    private SesIdentityService identityService;

    @BeforeEach
    void setUp() {
        SesServiceTestBuilder builder = SesServiceTestBuilder.create();
        service = builder.build();
        identityService = builder.identityService();
    }

    private static SendEmailRequest.Builder simple() {
        return SendEmailRequest.builder().source(ALICE).toAddresses(List.of(TO)).region(REGION).content(SIMPLE);
    }

    private static SendEmailRequest.Builder raw(String... headers) {
        StringBuilder message = new StringBuilder();
        for (String header : headers) {
            message.append(header).append("\r\n");
        }
        message.append("From: ").append(ALICE).append("\r\nTo: ").append(TO).append("\r\nSubject: s\r\n\r\nbody");
        return SendEmailRequest.builder().region(REGION).content(new EmailContent.Raw(encode(message.toString())));
    }

    private static String encode(String message) {
        return Base64.getEncoder().encodeToString(message.getBytes(StandardCharsets.UTF_8));
    }

    /** A v2 raw send, which passes its one From ARN as both the source and the From ARN. */
    private static SendEmailRequest.Builder rawV2(String fromArn) {
        String message = "From: " + ALICE + "\r\nTo: " + TO + "\r\nSubject: s\r\n\r\nbody";
        return SendEmailRequest.builder().region(REGION).sourceArn(fromArn).fromArn(fromArn)
                .content(new EmailContent.Raw(encode(message), true));
    }

    private static void assertRefused(String code, String message, Executable send) {
        AwsException e = assertThrows(AwsException.class, send);
        assertEquals(message, e.getMessage());
        assertEquals(code, e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    private static String notValid(String label, String arn) {
        return "The " + label + " ARN <" + arn + "> is not a valid SES identity.";
    }

    private static String notAligned(String address, String arn) {
        return "The address '" + address + "' does not align with the given ARN '" + arn + "'.";
    }

    @Test
    void simpleSend_malformedSourceArn_isRefusedAsTheFromArn() {
        assertRefused("InvalidParameterValue", notValid("From", "not-an-arn"),
                () -> service.sendEmail(simple().sourceArn("not-an-arn").build()));
    }

    @Test
    void simpleSend_malformedReturnPathArnWithAReturnPath_isRefusedAsTheReturnPathArn() {
        assertRefused("InvalidParameterValue", notValid("Return Path", "not-an-arn"),
                () -> service.sendEmail(simple().returnPath(BOUNCE).returnPathArn("not-an-arn").build()));
    }

    @Test
    void simpleSend_malformedArnIsRefusedEvenForAVerifiedSender() {
        // Unprobed: only an unverified sender was probed.
        identityService.verifyEmailIdentity(ALICE, REGION);

        assertRefused("InvalidParameterValue", notValid("From", "not-an-arn"),
                () -> service.sendEmail(simple().sourceArn("not-an-arn").build()));
    }

    @Test
    void simpleSend_sourceArnThatDoesNotCoverTheSource_doesNotAlign() {
        assertRefused("InvalidParameterValue", notAligned(ALICE, OTHER_DOMAIN_ARN),
                () -> service.sendEmail(simple().sourceArn(OTHER_DOMAIN_ARN).build()));
    }

    @Test
    void simpleSend_alignmentReadsTheMailboxOfADisplayNameSource() {
        // Unprobed: which form of the address AWS echoes for a display-name source.
        assertRefused("InvalidParameterValue", notAligned(ALICE, OTHER_DOMAIN_ARN),
                () -> service.sendEmail(simple().source("Alice <" + ALICE + ">").sourceArn(OTHER_DOMAIN_ARN)
                        .build()));
    }

    @Test
    void simpleSend_unverifiedSourceWithItsOwnIdentityArn_isListedByTheArn() {
        assertRefused("MessageRejected", NOT_VERIFIED + DOMAIN_ARN,
                () -> service.sendEmail(simple().sourceArn(DOMAIN_ARN).build()));
    }

    @Test
    void simpleSend_unverifiedReturnPathWithoutAnArn_isListedBesideTheSourceArn() {
        // Unprobed combination.
        assertRefused("MessageRejected", NOT_VERIFIED + DOMAIN_ARN + ", bounce@other.example.com",
                () -> service.sendEmail(simple().sourceArn(DOMAIN_ARN).returnPath("bounce@other.example.com")
                        .build()));
    }

    @Test
    void simpleSend_verifiedSourceWithItsOwnIdentityArn_isSent() {
        // Unprobed: a verified sender.
        identityService.verifyEmailIdentity(ALICE, REGION);

        assertDoesNotThrow(() -> service.sendEmail(simple().sourceArn(DOMAIN_ARN).build()));
    }

    @Test
    void simpleSend_returnPathArnWithoutAReturnPath_isNotRead() {
        // Probed with another account's identity ARN; a malformed value alone was not.
        identityService.verifyEmailIdentity(ALICE, REGION);

        assertDoesNotThrow(() -> service.sendEmail(simple().returnPathArn(FOREIGN_ARN).build()));
        assertDoesNotThrow(() -> service.sendEmail(simple().returnPathArn("not-an-arn").build()));
        assertRefused("MessageRejected", NOT_VERIFIED + "bob@mail.example.com",
                () -> service.sendEmail(simple().source("bob@mail.example.com").returnPathArn(FOREIGN_ARN)
                        .build()));
    }

    @Test
    void simpleSend_blankArn_isNotRead() {
        assertRefused("MessageRejected", NOT_VERIFIED + ALICE,
                () -> service.sendEmail(simple().sourceArn("").build()));
    }

    @Test
    void rawSend_malformedFromArn_isRefused() {
        assertRefused("InvalidParameterValue", notValid("From", "not-an-arn"),
                () -> service.sendEmail(raw().fromArn("not-an-arn").build()));
    }

    @Test
    void rawSend_malformedReturnPathArnWithoutAnyReturnPath_isRefused() {
        assertRefused("InvalidParameterValue", notValid("Return Path", "not-an-arn"),
                () -> service.sendEmail(raw().returnPathArn("not-an-arn").build()));
    }

    @Test
    void rawSend_fromArnThatDoesNotCoverTheFromHeader_doesNotAlign() {
        // Unprobed on a raw send: the member is checked as on a simple send.
        assertRefused("InvalidParameterValue", notAligned(ALICE, OTHER_DOMAIN_ARN),
                () -> service.sendEmail(raw().fromArn(OTHER_DOMAIN_ARN).build()));
    }

    @Test
    void rawSend_unverifiedFromHeaderWithItsOwnIdentityArn_isListedByTheArn() {
        // Unprobed on a raw send.
        assertRefused("MessageRejected", NOT_VERIFIED + DOMAIN_ARN,
                () -> service.sendEmail(raw().fromArn(DOMAIN_ARN).build()));
    }

    @Test
    void rawSend_v1SourceArn_isNotCheckedForShapeOrAlignment() {
        assertRefused("MessageRejected", NOT_VERIFIED + ALICE,
                () -> service.sendEmail(raw().sourceArn("not-an-arn").build()));
        assertRefused("MessageRejected", NOT_VERIFIED + ALICE,
                () -> service.sendEmail(raw().source(ALICE).sourceArn(OTHER_DOMAIN_ARN).build()));
    }

    @Test
    void rawSend_arnHeaders_areNotCheckedForShapeOrAlignment() {
        // Unprobed: the X-SES-*-ARN headers keep marking a delegate only.
        assertRefused("MessageRejected", NOT_VERIFIED + ALICE,
                () -> service.sendEmail(raw("X-SES-FROM-ARN: not-an-arn", "X-SES-RETURN-PATH-ARN: not-an-arn",
                        "X-SES-SOURCE-ARN: " + OTHER_DOMAIN_ARN).build()));
    }

    @Test
    void rawSend_v2FromArn_checksTheSenderParameter() {
        // Unprobed on a v2 raw send.
        assertRefused("InvalidParameterValue", notAligned(ALICE, OTHER_DOMAIN_ARN),
                () -> service.sendEmail(rawV2(OTHER_DOMAIN_ARN).source(ALICE).build()));
        assertRefused("InvalidParameterValue", notAligned(ALICE, OTHER_DOMAIN_ARN),
                () -> service.sendEmail(rawV2(OTHER_DOMAIN_ARN).toAddresses(List.of(TO)).build()));
    }

    @Test
    void rawSend_v1SourceIsNotCheckedEvenWhenSourceArnRepeatsTheFromArn() {
        identityService.verifyEmailIdentity(ALICE, REGION);
        identityService.verifyEmailIdentity("bob@other.example.com", REGION);

        assertDoesNotThrow(() -> service.sendEmail(raw().source("bob@other.example.com").toAddresses(List.of(TO))
                .sourceArn(DOMAIN_ARN).fromArn(DOMAIN_ARN).build()));
    }

    @Test
    void rawSend_fromArnIsAlignedWithTheFirstFromMailboxOnly() {
        // Unprobed with several From mailboxes.
        identityService.verifyEmailIdentity(ALICE, REGION);
        identityService.verifyEmailIdentity("bob@other.example.com", REGION);
        String message = "From: " + ALICE + ", bob@other.example.com\r\nTo: " + TO + "\r\nSubject: s\r\n\r\nbody";

        assertDoesNotThrow(() -> service.sendEmail(SendEmailRequest.builder().region(REGION)
                .content(new EmailContent.Raw(encode(message))).fromArn(DOMAIN_ARN).build()));
    }

    @Test
    void rawSend_returnPathArnIsAlignedWithTheRequestReturnPathAheadOfTheHeader() {
        // Unprobed with both return paths.
        identityService.verifyEmailIdentity(ALICE, REGION);
        identityService.verifyEmailIdentity(BOUNCE, REGION);
        identityService.verifyEmailIdentity("bob@other.example.com", REGION);

        assertDoesNotThrow(() -> service.sendEmail(raw("Return-Path: <bob@other.example.com>")
                .returnPath(BOUNCE).returnPathArn(DOMAIN_ARN).build()));
        assertRefused("InvalidParameterValue", notAligned("bob@other.example.com", DOMAIN_ARN),
                () -> service.sendEmail(raw("Return-Path: <bob@other.example.com>").returnPathArn(DOMAIN_ARN)
                        .build()));
    }

    @Test
    void simpleSend_addressUsedWithAndWithoutAnArn_isListedOnce() {
        // Unprobed combination.
        assertRefused("MessageRejected", NOT_VERIFIED + DOMAIN_ARN,
                () -> service.sendEmail(simple().sourceArn(DOMAIN_ARN).returnPath(ALICE).build()));
    }

    @Test
    void bulkSend_identityArns_areNotCheckedForShapeOrAlignment() {
        // Unprobed on a bulk send beyond another account's ARN.
        SendBulkEmailRequest request = SendBulkEmailRequest.builder()
                .source(ALICE)
                .sourceArn("not-an-arn")
                .returnPath(BOUNCE)
                .returnPathArn(OTHER_DOMAIN_ARN)
                .region(REGION)
                .defaultContent(new EmailContent.InlineTemplate("s", "t", null, null, List.of()))
                .entries(List.of(new BulkEmailEntry(List.of(TO), List.of(), List.of(), null, List.of(), List.of())))
                .build();

        assertRefused("MessageRejected", NOT_VERIFIED + ALICE + ", " + BOUNCE,
                () -> service.sendBulkEmail(request));
    }
}
