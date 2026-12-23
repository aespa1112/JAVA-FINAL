package com.ledger.net;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 系統更新（Batch AN，設計 §4.3）：更新包簽章驗證、更新前備份、
 * 套用與失敗回復（rollback）。
 *
 * <p>簽章：Ed25519（JDK 內建、零依賴），離線私鑰簽署
 * {@code version + ":" + sha256Hex(packageBytes)}，程式以內嵌／設定
 * 公鑰驗證；驗證失敗拒絕套用。此為防推送污染的系統設計，
 * 與政府 CA 電子簽章無關。</p>
 *
 * <p>套用流程：驗雜湊與簽章 → 將目前版本檔案備份至
 * {@code <target>.bak-<currentVersion>} → 原子替換 → 寫版本檔；
 * 任一步失敗自動回復備份（rollback）並拋出例外。</p>
 */
public final class UpdateManager {

    private UpdateManager() {
    }

    public record ReleaseInfo(String version, String sha256, String signatureBase64,
                              boolean mandatory) {
    }

    public static KeyPair generateSigningKeyPair() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    public static String sign(PrivateKey key, String version, byte[] packageBytes) throws Exception {
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(key);
        sig.update(signedContent(version, packageBytes));
        return Base64.getEncoder().encodeToString(sig.sign());
    }

    public static boolean verify(PublicKey key, String version, byte[] packageBytes,
                                 String signatureBase64) {
        try {
            Signature sig = Signature.getInstance("Ed25519");
            sig.initVerify(key);
            sig.update(signedContent(version, packageBytes));
            return sig.verify(Base64.getDecoder().decode(signatureBase64));
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] signedContent(String version, byte[] packageBytes) {
        return (version + ":" + sha256Hex(packageBytes)).getBytes(StandardCharsets.UTF_8);
    }

    public static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static PublicKey publicKeyFromBase64(String base64) throws Exception {
        return KeyFactory.getInstance("Ed25519")
                .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(base64)));
    }

    public static PrivateKey privateKeyFromBase64(String base64) throws Exception {
        return KeyFactory.getInstance("Ed25519")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
    }

    public static String publicKeyBase64(PublicKey key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    /**
     * 套用更新：驗證 → 更新前備份 → 原子替換 → 寫版本檔；失敗 rollback。
     *
     * @param targetFile   目前程式檔案（如 jar）
     * @param versionFile  版本記錄檔
     * @param release      更新包資訊
     * @param packageBytes 更新包內容
     * @param publicKey    驗證公鑰
     * @return 備份檔路徑（無舊檔時 null）
     */
    public static Path applyUpdate(Path targetFile, Path versionFile, ReleaseInfo release,
                                   byte[] packageBytes, PublicKey publicKey) throws IOException {
        if (!sha256Hex(packageBytes).equalsIgnoreCase(release.sha256())) {
            throw new IOException("更新包雜湊不符，拒絕套用");
        }
        if (!verify(publicKey, release.version(), packageBytes, release.signatureBase64())) {
            throw new IOException("更新包簽章驗證失敗，拒絕套用");
        }
        String currentVersion = Files.exists(versionFile)
                ? Files.readString(versionFile).trim() : "unknown";
        Path backup = null;
        if (Files.exists(targetFile)) {
            backup = targetFile.resolveSibling(
                    targetFile.getFileName() + ".bak-" + currentVersion);
            Files.copy(targetFile, backup, StandardCopyOption.REPLACE_EXISTING);
        }
        Path tmp = targetFile.resolveSibling(targetFile.getFileName() + ".update-tmp");
        try {
            Files.write(tmp, packageBytes);
            Files.move(tmp, targetFile,
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            Files.writeString(versionFile, release.version());
        } catch (IOException e) {
            // rollback：回復更新前備份
            if (backup != null && Files.exists(backup)) {
                Files.copy(backup, targetFile, StandardCopyOption.REPLACE_EXISTING);
                Files.writeString(versionFile, currentVersion);
            }
            Files.deleteIfExists(tmp);
            throw new IOException("更新套用失敗，已回復舊版 " + currentVersion, e);
        }
        return backup;
    }

    /** 手動回復至備份檔（更新後異常時）。 */
    public static void rollback(Path targetFile, Path versionFile, Path backup,
                                String backupVersion) throws IOException {
        if (backup == null || !Files.exists(backup)) {
            throw new IOException("備份檔不存在，無法回復");
        }
        Files.copy(backup, targetFile, StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(versionFile, backupVersion);
    }

    /** 版本比較：點分數字逐段比較，a>b 回正、a<b 回負。 */
    public static int compareVersions(String a, String b) {
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            int va = i < pa.length ? parseSegment(pa[i]) : 0;
            int vb = i < pb.length ? parseSegment(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static int parseSegment(String s) {
        String digits = s.replaceAll("[^0-9].*$", "");
        return digits.isEmpty() ? 0 : Integer.parseInt(digits);
    }
}
