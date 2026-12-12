package io.floci.aws.services.ses.address;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ses.address.SesSendingIdentityArn.Member;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The refusals are probe-confirmed for the values named in each test; the cases marked unprobed pin
 * Floci's own reading.
 */
class SesSendingIdentityArnTest {

    private static final String REGION = "us-west-2";
    private static final String ACCOUNT = "111111111111";
    private static final String OTHER_ACCOUNT = "222222222222";
    private static final String ALICE = "alice@mail.example.com";
    private static final String DOMAIN_ARN = identityArn(REGION, ACCOUNT, "mail.example.com");

    private static String identityArn(String region, String account, String identity) {
        return "arn:aws:ses:" + region + ":" + account + ":identity/" + identity;
    }

    private static void assertInvalid(String message, Executable call) {
        AwsException e = assertThrows(AwsException.class, call);
        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals(message, e.getMessage());
    }

    private static void assertNotValid(Member member, String label, String arn) {
        String message = "The " + label + " ARN <" + arn + "> is not a valid SES identity.";
        assertInvalid(message, () -> SesSendingIdentityArn.requireIdentity(member, arn, REGION, ACCOUNT));
        assertInvalid(message, () -> SesSendingIdentityArn.requireAligned(member, arn, ALICE, REGION, ACCOUNT));
    }

    @Test
    void valueThatIsNotAnArn_isNotAValidIdentity() {
        assertNotValid(Member.FROM, "From", "not-an-arn");
        assertNotValid(Member.RETURN_PATH, "Return Path", "not-an-arn");
    }

    @Test
    void arnOfAnotherService_isNotAValidIdentity() {
        assertNotValid(Member.FROM, "From", "arn:aws:sns:us-west-2:111111111111:alice-topic");
        assertNotValid(Member.RETURN_PATH, "Return Path", "arn:aws:sns:us-west-2:111111111111:alice-topic");
    }

    @Test
    void sesArnThatIsNotAnIdentity_isNotAValidIdentity() {
        assertNotValid(Member.FROM, "From", "arn:aws:ses:us-west-2:111111111111:configuration-set/alice");
    }

    @Test
    void arnOfAnotherAccountThatIsNotAnIdentity_isNotAValidIdentity() {
        // Unprobed with another account's id: the shape is read before the account.
        assertNotValid(Member.FROM, "From", "arn:aws:ses:us-west-2:222222222222:configuration-set/alice");
        assertNotValid(Member.FROM, "From", "arn:aws:sns:us-west-2:222222222222:identity/mail.example.com");
    }

    @Test
    void identityArnOfAnotherRegion_isNotAValidIdentity() {
        assertNotValid(Member.FROM, "From", identityArn("us-east-1", ACCOUNT, "mail.example.com"));
    }

    @Test
    void identityArnWithoutAName_isNotAValidIdentity() {
        // Unprobed.
        assertNotValid(Member.FROM, "From", identityArn(REGION, ACCOUNT, ""));
    }

    @Test
    void identityArnOfAnotherPartition_isNotAValidIdentity() {
        // Unprobed.
        assertNotValid(Member.FROM, "From", "arn:aws-cn:ses:us-west-2:111111111111:identity/mail.example.com");
    }

    @Test
    void blankArn_isNotRead() {
        assertDoesNotThrow(() -> SesSendingIdentityArn.requireIdentity(Member.FROM, null, REGION, ACCOUNT));
        assertDoesNotThrow(() -> SesSendingIdentityArn.requireIdentity(Member.FROM, "", REGION, ACCOUNT));
    }

    @Test
    void ownIdentityThatDoesNotCoverTheAddress_doesNotAlign() {
        String arn = identityArn(REGION, ACCOUNT, "mail-none.example.com");

        assertInvalid("The address '" + ALICE + "' does not align with the given ARN '" + arn + "'.",
                () -> SesSendingIdentityArn.requireAligned(Member.FROM, arn, ALICE, REGION, ACCOUNT));
        assertInvalid("The address '" + ALICE + "' does not align with the given ARN '" + arn + "'.",
                () -> SesSendingIdentityArn.requireAligned(Member.RETURN_PATH, arn, ALICE, REGION, ACCOUNT));
    }

    @Test
    void ownIdentityOfTheAddressDomain_aligns() {
        assertDoesNotThrow(
                () -> SesSendingIdentityArn.requireAligned(Member.FROM, DOMAIN_ARN, ALICE, REGION, ACCOUNT));
    }

    @Test
    void ownIdentityOfTheAddressItselfOrAParentDomain_aligns() {
        // Unprobed: the same reach as the verified-sender rule.
        assertDoesNotThrow(() -> SesSendingIdentityArn.requireAligned(Member.FROM,
                identityArn(REGION, ACCOUNT, ALICE), ALICE, REGION, ACCOUNT));
        assertDoesNotThrow(() -> SesSendingIdentityArn.requireAligned(Member.FROM,
                identityArn(REGION, ACCOUNT, "example.com"), ALICE, REGION, ACCOUNT));
    }

    @Test
    void ownIdentityInAnotherCaseOrOfABareTopLevelDomain_doesNotAlign() {
        // Unprobed: the verified-sender rule matches case-sensitively and stops before a bare
        // top-level domain.
        for (String identity : new String[] {"Mail.Example.com", "com"}) {
            String arn = identityArn(REGION, ACCOUNT, identity);
            assertInvalid("The address '" + ALICE + "' does not align with the given ARN '" + arn + "'.",
                    () -> SesSendingIdentityArn.requireAligned(Member.FROM, arn, ALICE, REGION, ACCOUNT));
        }
    }

    @Test
    void ownIdentityOfADomainThatOnlyEndsLikeTheAddressDomain_doesNotAlign() {
        String arn = identityArn(REGION, ACCOUNT, "ail.example.com");

        assertInvalid("The address '" + ALICE + "' does not align with the given ARN '" + arn + "'.",
                () -> SesSendingIdentityArn.requireAligned(Member.FROM, arn, ALICE, REGION, ACCOUNT));
        String otherAddress = identityArn(REGION, ACCOUNT, "bob@mail.example.com");
        assertInvalid("The address '" + ALICE + "' does not align with the given ARN '" + otherAddress + "'.",
                () -> SesSendingIdentityArn.requireAligned(Member.FROM, otherAddress, ALICE, REGION, ACCOUNT));
    }

    @Test
    void identityOfAnotherAccount_isLeftToSendingAuthorization() {
        // AWS answers it with a 403 from the identity's policy, which Floci does not evaluate.
        assertDoesNotThrow(() -> SesSendingIdentityArn.requireAligned(Member.FROM,
                identityArn(REGION, OTHER_ACCOUNT, "unrelated.example.com"), ALICE, REGION, ACCOUNT));
        assertDoesNotThrow(() -> SesSendingIdentityArn.requireIdentity(Member.RETURN_PATH,
                identityArn("us-east-1", OTHER_ACCOUNT, "unrelated.example.com"), REGION, ACCOUNT));
    }
}
