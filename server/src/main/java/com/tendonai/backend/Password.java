package com.tendonai.backend;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/** PBKDF2WithHmacSHA256，120000 次迭代；数据库里只存 iter$salt$hash。 */
public final class Password {
    private static final int ITERATIONS = 120_000;
    private static final int BITS = 256;
    private static final SecureRandom RANDOM = new SecureRandom();

    private Password() {}

    public static String hash(String plain) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        try {
            byte[] key = derive(plain.toCharArray(), salt, ITERATIONS);
            return ITERATIONS + "$" + Base64.getEncoder().encodeToString(salt)
                    + "$" + Base64.getEncoder().encodeToString(key);
        } catch (Exception e) {
            throw new IllegalStateException("密码哈希失败", e);
        }
    }

    public static boolean verify(String plain, String stored) {
        try {
            String[] parts = stored.split("\\$", -1);
            if (parts.length != 3) return false;
            int iter = Integer.parseInt(parts[0]);
            if (iter < 10_000 || iter > 2_000_000) return false;
            byte[] salt = Base64.getDecoder().decode(parts[1]);
            byte[] expected = Base64.getDecoder().decode(parts[2]);
            byte[] actual = derive(plain.toCharArray(), salt, iter);
            return MessageDigest.isEqual(expected, actual);
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] derive(char[] chars, byte[] salt, int iter) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(chars, salt, iter, BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }
}
