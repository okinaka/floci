package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ses.model.BulkEmailEntry;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.EmailContent;
import io.floci.aws.services.ses.model.SendBulkEmailRequest;
import io.floci.aws.services.ses.model.SendEmailRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A bulk send looks its configuration set up first, then checks the sender, and only then refuses
 * a paused set (probe-confirmed on v2 SendBulkEmail and v1 SendBulkTemplatedEmail). A single send
 * refuses the paused set ahead of the sender.
 */
class SesServiceBulkConfigurationSetOrderTest {

    private static final String REGION = "us-east-1";
    private static final String SENDER = "alice@example.com";
    private static final String TO = "bob@example.com";
    private static final String PAUSED_SET = "paused-set";
    private static final EmailContent.InlineTemplate INLINE =
            new EmailContent.InlineTemplate("s", "t", null, null, List.of());

    private SesServiceTestBuilder builder;
    private SesService service;

    @BeforeEach
    void setUp() {
        builder = SesServiceTestBuilder.create();
        service = builder.build();
        service.createConfigurationSet(new ConfigurationSet(PAUSED_SET), REGION);
        builder.configSetService().setSendingEnabled(PAUSED_SET, false, REGION);
    }

    @Test
    void bulkSend_pausedSetAndUnverifiedSender_isRejectedForTheSender() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.sendBulkEmail(bulkRequest(PAUSED_SET, List.of(TO))));

        assertEquals("MessageRejected", e.getErrorCode());
    }

    @Test
    void bulkSend_pausedSetAndVerifiedSender_isRefusedByThePause() {
        builder.identityService().verifyEmailIdentity(SENDER, REGION);

        AwsException e = assertThrows(AwsException.class,
                () -> service.sendBulkEmail(bulkRequest(PAUSED_SET, List.of(TO))));

        assertPaused(e);
    }

    @Test
    void bulkSend_unknownSetAndUnverifiedSender_isRefusedForTheSet() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.sendBulkEmail(bulkRequest("missing-set", List.of(TO))));

        assertEquals("ConfigurationSetDoesNotExist", e.getErrorCode());
    }

    @Test
    void bulkSend_pausedSetAndPausedAccount_isRefusedByTheSet() {
        builder.identityService().verifyEmailIdentity(SENDER, REGION);
        builder.accountService().setAccountSendingEnabled(REGION, false);

        AwsException e = assertThrows(AwsException.class,
                () -> service.sendBulkEmail(bulkRequest(PAUSED_SET, List.of(TO))));

        assertPaused(e);
    }

    @Test
    void bulkSend_pausedSetAndNoRecipient_isRefusedByThePause() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.sendBulkEmail(bulkRequest(PAUSED_SET, List.of())));

        assertPaused(e);
    }

    @Test
    void singleSend_pausedSetAndUnverifiedSender_isRefusedByThePause() {
        AwsException e = assertThrows(AwsException.class, () -> service.sendEmail(SendEmailRequest.builder()
                .source(SENDER)
                .toAddresses(List.of(TO))
                .region(REGION)
                .configurationSetName(PAUSED_SET)
                .content(INLINE)
                .build()));

        assertPaused(e);
    }

    private static SendBulkEmailRequest bulkRequest(String configurationSet, List<String> toAddresses) {
        return SendBulkEmailRequest.builder()
                .source(SENDER)
                .region(REGION)
                .configurationSetName(configurationSet)
                .defaultContent(INLINE)
                .entries(List.of(new BulkEmailEntry(toAddresses, null, null, null, null, null)))
                .build();
    }

    private static void assertPaused(AwsException e) {
        assertEquals("ConfigurationSetSendingPausedException", e.getErrorCode());
        assertEquals("Sending is paused for configuration set " + PAUSED_SET, e.getMessage());
        assertEquals(400, e.getHttpStatus());
    }
}
