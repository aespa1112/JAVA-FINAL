package com.ledger.net;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Properties;
import java.util.Set;

/**
 * TOFU 憑證指紋持久化（Batch AV，優化建議第 3 項）。
 *
 * <p>首次連線人工確認的伺服器憑證指紋依 {@code host:port} 持久化至
 * {@code ~/.ledger_security/pinned_fingerprints.properties}，程式重啟後
 * 自動比對；指紋變更視為疑似中間人攻擊，呼叫端須明確警告並拒絕
 * 連線（不得自動更新釘選）。目錄／檔案權限收斂為 owner-only
 * （POSIX 700/600，非 POSIX 平台盡力而為）。</p>
 */
public final class PinnedFingerprints {

    public enum Verdict { MATCH, MISMATCH, UNPINNED }

    private final Path file;

    public PinnedFingerprints() {
        this(Path.of(System.getProperty("user.home"), ".ledger_security",
                "pinned_fingerprints.properties"));
    }

    /** 測試注入路徑。 */
    public PinnedFingerprints(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    private static String key(String host, int port) {
        return host.trim().toLowerCase(java.util.Locale.ROOT) + ":" + port;
    }

    private synchronized Properties load() throws IOException {
        Properties props = new Properties();
        if (Files.exists(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                props.load(in);
            }
        }
        return props;
    }

    /** 已釘選指紋；未釘選回 null。 */
    public synchronized String pinned(String host, int port) throws IOException {
        String value = load().getProperty(key(host, port));
        return value == null || value.isBlank() ? null : value.trim();
    }

    public synchronized Verdict verify(String host, int port, String fingerprint)
            throws IOException {
        String pinned = pinned(host, port);
        if (pinned == null) return Verdict.UNPINNED;
        return pinned.equalsIgnoreCase(fingerprint) ? Verdict.MATCH : Verdict.MISMATCH;
    }

    /** 釘選（首次確認後呼叫）；覆寫同 host:port 的舊值。 */
    public synchronized void pin(String host, int port, String fingerprint) throws IOException {
        Properties props = load();
        props.setProperty(key(host, port), fingerprint.trim());
        Path dir = file.getParent();
        if (dir != null) {
            Files.createDirectories(dir);
            restrict(dir, "rwx------");
        }
        try (OutputStream out = Files.newOutputStream(file)) {
            props.store(out, "JAVA-FINAL pinned server certificate fingerprints (TOFU)");
        }
        restrict(file, "rw-------");
    }

    private static void restrict(Path path, String perms) {
        try {
            Set<PosixFilePermission> set = PosixFilePermissions.fromString(perms);
            Files.setPosixFilePermissions(path, set);
        } catch (Exception ignored) {
            // 非 POSIX 平台（如 Windows）無此權限模型，盡力而為不阻擋釘選
        }
    }
}
