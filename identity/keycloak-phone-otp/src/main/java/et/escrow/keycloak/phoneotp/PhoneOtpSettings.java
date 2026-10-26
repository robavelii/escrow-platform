package et.escrow.keycloak.phoneotp;

import java.time.Duration;

/** How the phone sign-in behaves. Set once per Keycloak node (PhoneOtpAuthenticatorFactory). */
record PhoneOtpSettings(
        int codeLength,
        Duration codeTtl,
        int maxAttempts,
        int maxSendsPerLogin,
        String newUserRole) {
    PhoneOtpSettings {
        if (codeLength < 4 || codeLength > 10) {
            throw new IllegalArgumentException("code-length must be 4..10");
        }
        if (codeTtl.isNegative() || codeTtl.isZero()) {
            throw new IllegalArgumentException("code-ttl must be positive");
        }
        if (maxAttempts < 1 || maxSendsPerLogin < 1) {
            throw new IllegalArgumentException("max-attempts and max-sends-per-login must be at least 1");
        }
    }
}
