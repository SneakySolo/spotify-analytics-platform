package com.spotifyanalytics.platform.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

@Service
public class TokenCryptoService {

    private final byte[] key;
    private final SecureRandom random = new SecureRandom();

    // this constructor gets the encryption key from application.yml,
    // the one we  actually input export TOKEN_ENCRYPTION_KEY="$(openssl rand -base64 32)" during startup
    public TokenCryptoService(@Value("${encryption.key:}") String encodedKey) {
        if (encodedKey == null || encodedKey.isBlank()) {
            key = null;
            return;
        }

        try {
            key = Base64.getDecoder().decode(encodedKey); // then we convert it into bytes
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(
                    "TOKEN_ENCRYPTION_KEY must be base64", exception);
        }

        if (key.length != 32) { // the converted bytes must be exactly 32 bytes
            throw new IllegalStateException(
                    "TOKEN_ENCRYPTION_KEY must decode to 32 bytes");
        }
    }

    public String encrypt(String plaintext) {
        try {
            requireKey(); // this checks if key is present or not, if not then it all ends right here

            // then we generate a nonce(unique random value)
            byte[] nonce = new byte[12];
            random.nextBytes(nonce);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding"); // create a cipher by creating an AES encryption mechanism using GCM mode
            cipher.init( // then we init it
                    Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(128, nonce));

            // then we convert the token into bytes and encrypting it
            byte[] ciphertext = cipher.doFinal(
                    plaintext.getBytes(StandardCharsets.UTF_8));

            // then at last, return the encrypted data (nonce + token)
            return Base64.getEncoder().encodeToString(nonce)
                    + ":"
                    + Base64.getEncoder().encodeToString(ciphertext);
        } catch (Exception exception) {
            throw new IllegalStateException("Could not encrypt token", exception);
        }
    }

    public String decrypt(String storedValue) {
        try {
            requireKey(); // make sure encryption key exists
            String[] parts = storedValue.split(":", 2); // separate nonce and ciphertext
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding"); // create cipher using the same encryption mechanism used earlier
            cipher.init( // start decryp
                    Cipher.DECRYPT_MODE,
                    new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(
                            128,
                            Base64.getDecoder().decode(parts[0])));

            return new String(
                    cipher.doFinal(Base64.getDecoder().decode(parts[1])), // decode
                    StandardCharsets.UTF_8); // convert bytes into normal text
        } catch (Exception exception) {
            throw new IllegalStateException("Could not decrypt token", exception);
        }
    }

    private void requireKey() {
        if (key == null) {
            throw new IllegalStateException("TOKEN_ENCRYPTION_KEY is required");
        }
    }
}
