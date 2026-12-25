package com.ledger.util;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.KeySpec;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * PBKDF2 密碼雜湊（Batch BB 物理隔離抽離）：原位於 AuthService，
 * 系統 server 僅需雜湊／驗證管理員密碼，不應因此把整個帳務
 * service 層拉進 system-server jar，故抽至 util 供兩邊共用。
 * 格式與既有相同：pbkdf2$迭代數$saltBase64$hashBase64。
 */
public final class PasswordHasher {

    private static final int SALT_LEN = 16;
    private static final int KEY_LEN = 256;

    private PasswordHasher() {
    }

    /** 以指定迭代數雜湊（迭代數政策由呼叫端決定，見 AuthService）。 */
    public static String hash(String plain, int iterations) {
        try {
            byte[] salt = new byte[SALT_LEN];
            new SecureRandom().nextBytes(salt);
            byte[] hash = pbkdf2(plain.toCharArray(), salt, iterations);
            return "pbkdf2$" + iterations + "$"
                    + Base64.getEncoder().encodeToString(salt) + "$"
                    + Base64.getEncoder().encodeToString(hash);
        } catch (Exception e) {
            throw new IllegalStateException("密碼雜湊失敗: " + e.getMessage(), e);
        }
    }

    /** 驗證密碼；舊明文格式（非 pbkdf2$ 前綴）維持相容比對。 */
    public static boolean verify(String plain, String stored) {
        if (stored == null) return false;
        if (!stored.startsWith("pbkdf2$")) return stored.equals(plain);
        try {
            String[] parts = stored.split("\\$");
            if (parts.length != 4) return false;
            int iter = Integer.parseInt(parts[1]);
            byte[] salt = Base64.getDecoder().decode(parts[2]);
            byte[] expected = Base64.getDecoder().decode(parts[3]);
            byte[] actual = pbkdf2(plain.toCharArray(), salt, iter);
            return MessageDigest.isEqual(expected, actual);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 系統 server 用的迭代數：正式 210,000；僅 LEDGER_ENV=TEST 時
     * 調低至 1,000（Batch BE 精簡：原「雙條件」中 testMode 內含
     * testEnv，布林上恆等於單一 testEnv 條件；AuthService 的
     * testEnv && SessionContext.isTestMode() 因 isTestMode() 亦含
     * LEDGER_ENV=TEST，實際等效條件同為 LEDGER_ENV=TEST，兩邊一致。
     * 系統 server 為獨立程序，看不到 SessionContext 旗標。）
     */
    public static int systemServerIterations() {
        return iterationsForEnv(System.getenv().getOrDefault("LEDGER_ENV", "PRODUCTION"));
    }

    /** 純函式供測試釘住政策：TEST（不分大小寫）→1,000，其餘→210,000。 */
    static int iterationsForEnv(String env) {
        return "TEST".equalsIgnoreCase(env) ? 1_000 : 210_000;
    }

    private static byte[] pbkdf2(char[] password, byte[] salt, int iterations) throws Exception {
        KeySpec spec = new PBEKeySpec(password, salt, iterations, KEY_LEN);
        SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        return skf.generateSecret(spec).getEncoded();
    }
}
