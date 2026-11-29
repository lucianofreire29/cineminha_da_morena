package br.com.cineminhadamorena;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

final class Room {
    private static final String WATCH_URL = "https://sessao-a-dois.lucianofreiregamepla.chatgpt.site/";
    private static final SecureRandom RANDOM = new SecureRandom();

    final String secret = randomId();
    final String host = peerId(secret, "host");
    final String viewer = peerId(secret, "viewer");
    final String socketToken = randomId();

    String invitation() {
        return WATCH_URL + "#sala=" + secret;
    }

    static String randomId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return toHex(bytes);
    }

    private static String peerId(String secret, String role) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((secret + ":" + role).getBytes(StandardCharsets.UTF_8));
            return "cineminha-" + toHex(hash).substring(0, 32);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String toHex(byte[] bytes) {
        final char[] digits = "0123456789abcdef".toCharArray();
        char[] result = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            result[i * 2] = digits[value >>> 4];
            result[i * 2 + 1] = digits[value & 0xf];
        }
        return new String(result);
    }
}
