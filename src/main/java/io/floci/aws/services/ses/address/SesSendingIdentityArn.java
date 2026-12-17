package io.floci.aws.services.ses.address;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;

import java.util.Optional;

/**
 * The identity ARN members of a send: v1 {@code SourceArn}, {@code FromArn} and
 * {@code ReturnPathArn}, v2 {@code FromEmailAddressIdentityArn} and
 * {@code FeedbackForwardingEmailAddressIdentityArn}. Probe-confirmed on v1 and v2: a value that is
 * not an SES identity ARN of the request's region is refused, and so is an identity of the caller's
 * account that does not cover the address it is given for, whether or not that identity exists.
 * The v2 controller remaps the code to BadRequestException.
 *
 * <p>An identity of another account is left alone here: AWS answers it from that identity's
 * sending-authorization policy, which Floci does not evaluate.
 */
public final class SesSendingIdentityArn {

    /** The address an ARN member stands for, as AWS names it in its errors. */
    public enum Member {
        FROM("From"),
        RETURN_PATH("Return Path");

        private final String label;

        Member(String label) {
            this.label = label;
        }
    }

    private static final String IDENTITY_PREFIX = "identity/";

    private SesSendingIdentityArn() {
    }

    /** Refuses {@code arn} unless it is blank or names an SES identity usable in {@code region}. */
    public static void requireIdentity(Member member, String arn, String region, String accountId) {
        if (arn != null && !arn.isBlank()) {
            ownIdentity(member, arn, region, accountId);
        }
    }

    /**
     * {@link #requireIdentity} for an ARN given with {@code address}, a bare mailbox: an identity of
     * the caller's account must be the address itself, its domain or a parent domain. Only an
     * unrelated domain was probed; the reach, the case-sensitive match and the stop before a bare
     * top-level domain follow the verified-sender rule of {@code SesIdentityService}.
     */
    public static void requireAligned(Member member, String arn, String address, String region,
                                      String accountId) {
        Optional<String> identity = ownIdentity(member, arn, region, accountId);
        if (identity.isPresent() && !covers(identity.get(), address)) {
            throw invalid("The address '" + address + "' does not align with the given ARN '" + arn + "'.");
        }
    }

    // The identity's name, or empty for another account's identity. The other-region refusal was
    // probed with the caller's own account only, so another account's ARN is not checked for it.
    private static Optional<String> ownIdentity(Member member, String arn, String region, String accountId) {
        String name = AwsArnUtils.resourceIfArnFor(arn, "ses")
                .filter(resource -> resource.startsWith(IDENTITY_PREFIX))
                .map(resource -> resource.substring(IDENTITY_PREFIX.length()))
                .filter(identity -> !identity.isEmpty())
                .orElseThrow(() -> notValid(member, arn));
        if (AwsArnUtils.isForeignAccount(AwsArnUtils.parse(arn), accountId)) {
            return Optional.empty();
        }
        if (AwsArnUtils.parseIfArnIn(arn, "ses", region).isEmpty()) {
            throw notValid(member, arn);
        }
        return Optional.of(name);
    }

    private static boolean covers(String identity, String address) {
        if (identity.indexOf('@') >= 0) {
            return identity.equals(address);
        }
        String domain = address.substring(address.lastIndexOf('@') + 1);
        return domain.equals(identity) || (identity.indexOf('.') >= 0 && domain.endsWith("." + identity));
    }

    private static AwsException notValid(Member member, String arn) {
        return invalid("The " + member.label + " ARN <" + arn + "> is not a valid SES identity.");
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }
}
