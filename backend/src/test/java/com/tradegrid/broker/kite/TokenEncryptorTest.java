package com.tradegrid.broker.kite;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TokenEncryptorTest {

    private final TokenEncryptor encryptor = new TokenEncryptor();

    @Test
    void encryptsAndDecryptsRoundTripWithRandomIv() {
        String secret = "my-super-secret-key";
        String token = "kite_daily_access_token_12345";

        String enc1 = encryptor.encrypt(token, secret);
        String enc2 = encryptor.encrypt(token, secret);

        assertThat(enc1).isNotEqualTo(token);
        assertThat(enc1).isNotEqualTo(enc2);
        assertThat(encryptor.decrypt(enc1, secret)).isEqualTo(token);
        assertThat(encryptor.decrypt(enc2, secret)).isEqualTo(token);
    }

    @Test
    void rejectsTamperedCiphertextOrWrongSecret() {
        String enc = encryptor.encrypt("secret_token", "secret-1");
        assertThatThrownBy(() -> encryptor.decrypt(enc, "wrong-secret"))
                .isInstanceOf(IllegalStateException.class);
    }
}
