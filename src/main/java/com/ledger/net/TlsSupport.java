package com.ledger.net;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.InetAddress;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.function.Predicate;

/**
 * TLS 支援（Batch AK，設計 §4）：客戶伺服器自簽憑證＋工作站指紋釘選（TOFU）。
 * 零新依賴（JDK SSLSocket）；不提供「關閉 TLS」開關，明文僅測試回環亦不開放——
 * 本批起所有 socket 連線皆 TLS。
 *
 * <p>自簽憑證以 JDK 內附 keytool 產生至 PKCS12 keystore（首次啟動產生、
 * 之後載入）；工作站首次連線由呼叫端確認指紋後釘選，之後指紋不符即拒絕。
 * 憑證密碼由部署設定提供，不寫入 log。</p>
 */
public final class TlsSupport {

    private TlsSupport() {
    }

    /**
     * 綁定位址解析（Batch AU 第 2 項、BB 抽離共用）：CLI 參數優先，
     * 其次環境變數值，皆未設定回 loopback ::1（fail-safe）。
     */
    static InetAddress resolveBindAddress(String cliArg, String envValue) throws Exception {
        String chosen = (cliArg != null && !cliArg.isBlank()) ? cliArg.trim()
                : (envValue != null && !envValue.isBlank()) ? envValue.trim() : null;
        return chosen == null ? InetAddress.getByName("::1") : InetAddress.getByName(chosen);
    }


    /** keytool 密碼環境變數名（Batch AS 健檢 P1）：密碼經子程序環境傳入，不出現在命令列。 */
    static final String KEYSTORE_PASSWORD_ENV = "LEDGER_KEYSTORE_PASSWORD";

    /**
     * keytool 命令列（不含密碼）：以 -storepass:env／-keypass:env 指示
     * keytool 自環境變數讀取密碼，避免 ps／/proc/&lt;pid&gt;/cmdline 外洩。
     */
    static java.util.List<String> keytoolCommand(Path keyStorePath) {
        String keytool = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "keytool.exe" : "keytool")
                .toString();
        return java.util.List.of(keytool,
                "-genkeypair", "-alias", "ledger-server",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "3650",
                "-dname", "CN=ledger-server",
                "-keystore", keyStorePath.toString(),
                "-storetype", "PKCS12",
                "-storepass:env", KEYSTORE_PASSWORD_ENV,
                "-keypass:env", KEYSTORE_PASSWORD_ENV);
    }

    /** keystore 不存在時以 keytool 產生自簽憑證（RSA 2048、效期 10 年、CN=ledger-server）。 */
    public static void ensureSelfSignedKeyStore(Path keyStorePath, char[] password) throws IOException {
        if (Files.exists(keyStorePath)) return;
        if (keyStorePath.getParent() != null) Files.createDirectories(keyStorePath.getParent());
        ProcessBuilder pb = new ProcessBuilder(keytoolCommand(keyStorePath));
        pb.environment().put(KEYSTORE_PASSWORD_ENV, new String(password));
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String out = new String(proc.getInputStream().readAllBytes());
        try {
            if (proc.waitFor() != 0) {
                throw new IOException("keytool 產生自簽憑證失敗: " + out.strip());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("keytool 執行中斷", e);
        }
    }

    public static SSLContext serverContext(Path keyStorePath, char[] password) throws IOException {
        try {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(keyStorePath)) {
                ks.load(in, password);
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, password);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), null, new SecureRandom());
            return ctx;
        } catch (Exception e) {
            throw new IOException("載入伺服器憑證失敗", e);
        }
    }

    /** keystore 內第一張憑證的 SHA-256 指紋（小寫 hex），供工作站釘選核對。 */
    public static String keyStoreFingerprint(Path keyStorePath, char[] password) throws IOException {
        try {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(keyStorePath)) {
                ks.load(in, password);
            }
            var aliases = ks.aliases();
            while (aliases.hasMoreElements()) {
                var cert = ks.getCertificate(aliases.nextElement());
                if (cert != null) return fingerprint(cert.getEncoded());
            }
            throw new IOException("keystore 內無憑證");
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("讀取憑證指紋失敗", e);
        }
    }

    public static String fingerprint(byte[] certEncoded) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(certEncoded));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 工作站端 SSLContext：僅信任指紋經 {@code fingerprintAcceptor} 核准的伺服器憑證。
     * 已釘選時 acceptor 應比對釘選值；首次連線（TOFU）由呼叫端呈現指紋供人工確認。
     */
    public static SSLContext clientContext(Predicate<String> fingerprintAcceptor) throws IOException {
        X509TrustManager tm = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                throw new CertificateException("工作站不接受用戶端憑證驗證路徑");
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                if (chain == null || chain.length == 0) {
                    throw new CertificateException("伺服器未提供憑證");
                }
                String fp = fingerprint(chain[0].getEncoded());
                if (!fingerprintAcceptor.test(fp)) {
                    throw new CertificateException("伺服器憑證指紋未核准: " + fp);
                }
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{tm}, new SecureRandom());
            return ctx;
        } catch (Exception e) {
            throw new IOException("建立工作站 TLS context 失敗", e);
        }
    }
}
