package io.shellogue.ssh;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Encrypts stored private keys with AES-256-GCM. TEMPORARY (ADR 0005): the key comes from
 * {@code SHELLOGUE_SECRET}. If that is unset a random key is made at startup and stored keys stop being
 * readable after a restart, which makes Shellogue generate new ones.
 */
@Component
public class KeyCipher {

    private static final Logger log = LoggerFactory.getLogger(KeyCipher.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SecretKeySpec key;

    public KeyCipher(@Value("${shellogue.secret:}") String secret) {
        try {
            byte[] material;
            if (secret == null || secret.isBlank()) {
                log.warn("SHELLOGUE_SECRET is not set: generated SSH keys will not survive a restart. Set it to a long random value.");
                material = new byte[32];
                RANDOM.nextBytes(material);
            } else {
                material = secret.getBytes(StandardCharsets.UTF_8);
            }
            this.key = new SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(material), "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public String encrypt(byte[] plain) {
        try {
            byte[] iv = new byte[12];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(plain);
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Returns null when the value was encrypted with a different key. */
    public byte[] decrypt(String encoded) {
        try {
            byte[] all = Base64.getDecoder().decode(encoded);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, all, 0, 12));
            return c.doFinal(all, 12, all.length - 12);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
    }
}
