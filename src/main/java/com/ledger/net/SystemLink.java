package com.ledger.net;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Predicate;

/**
 * 客戶伺服器／工作站與系統伺服器的連結（Batch AN）：
 * 心跳回報租戶與版本、查詢授權狀態與最新版本、下載更新包並
 * 經 {@link UpdateManager} 驗證簽章後套用（更新前備份、失敗 rollback）。
 * 僅交換租戶識別／版本／更新包，不傳輸任何帳務資料（邊界寫死）。
 */
public final class SystemLink implements AutoCloseable {

    private final WorkstationClient client;
    private volatile String nodeTenantId;
    private volatile String nodeToken;

    private SystemLink(WorkstationClient client) {
        this.client = client;
    }

    /**
     * 設定節點憑證（Batch AV 第 4 項）：租戶 id＋管理員核發的節點 token。
     * 心跳／更新檢查／下載自動附帶；未設定時伺服器 fail-closed 拒絕。
     * token 不入 log。
     */
    public SystemLink withNodeCredentials(String tenantId, String nodeToken) {
        this.nodeTenantId = tenantId;
        this.nodeToken = nodeToken;
        return this;
    }

    private Payload nodePayload(String tenantId) {
        Payload p = Payload.create()
                .putString(SystemServer.F_TENANT_ID,
                        tenantId != null ? tenantId : nodeTenantId);
        if (nodeToken != null) p.putString(SystemServer.F_NODE_TOKEN, nodeToken);
        return p;
    }

    public static SystemLink connect(String host, int port,
                                     Predicate<String> fingerprintAcceptor) throws IOException {
        return new SystemLink(WorkstationClient.connect(host, port, fingerprintAcceptor));
    }

    /** 心跳：回報租戶與目前版本，回授權狀態與最新版本資訊。 */
    public Payload heartbeat(String tenantId, String currentVersion) throws IOException {
        return client.request(Protocol.MSG_NODE_HEARTBEAT, nodePayload(tenantId)
                .putString(SystemServer.F_VERSION, currentVersion));
    }

    public Payload checkUpdate(String tenantId, String currentVersion) throws IOException {
        return client.request(Protocol.MSG_UPDATE_CHECK, nodePayload(tenantId)
                .putString(SystemServer.F_VERSION, currentVersion));
    }

    /** 下載更新包 bytes 與簽章（串流分塊收集，核對總長與雜湊）。 */
    public DownloadedUpdate downloadUpdate(String version) throws IOException {
        // 重用附件下載的串流收集機制：以 UPDATE_DOWNLOAD 訊息送出
        byte[] pkg = client.downloadStream(Protocol.MSG_UPDATE_DOWNLOAD,
                nodePayload(null).putString(SystemServer.F_VERSION, version));
        Payload meta = client.lastDownloadMeta();
        return new DownloadedUpdate(version, pkg,
                meta.getString(Operations.F_SHA256),
                meta.getString(SystemServer.F_SIGNATURE));
    }

    public record DownloadedUpdate(String version, byte[] packageBytes,
                                   String sha256, String signatureBase64) {
    }

    /**
     * 檢查並套用更新：有新版才下載，驗簽章後套用（更新前備份、失敗 rollback）。
     *
     * @return 套用的新版本；無新版回 null
     */
    public String checkAndApplyUpdate(String tenantId, String currentVersion,
                                      Path targetFile, Path versionFile,
                                      PublicKey releasePublicKey) throws IOException {
        Payload check = checkUpdate(tenantId, currentVersion);
        String latest = check.getString(SystemServer.F_LATEST_VERSION);
        if (latest == null || UpdateManager.compareVersions(latest, currentVersion) <= 0) {
            return null;
        }
        DownloadedUpdate update = downloadUpdate(latest);
        UpdateManager.applyUpdate(targetFile, versionFile,
                new UpdateManager.ReleaseInfo(latest, update.sha256(), update.signatureBase64(),
                        Boolean.TRUE.equals(check.getBool(SystemServer.F_MANDATORY))),
                update.packageBytes(), releasePublicKey);
        return latest;
    }

    @Override
    public void close() {
        client.close();
    }

    /**
     * 系統伺服器離線寬限期（AO 批 §9 預設 (b)：寬限 7 天）。
     * 純邏輯可測：lastSuccess 持久化於檔案（ISO-8601 Instant 文字）；
     * 連線成功時 {@link #recordSuccess} 更新；離線檢查時寬限內回
     * {@link Status#GRACE}（可繼續運作）、逾限拋 {@link GraceExpiredException}
     * （呼叫端據此停用授權相關功能）。無紀錄（從未成功連線）視為逾限，
     * 不給寬限（fail-closed）。
     */
    public static final class GraceTracker {

        public static final Duration GRACE_PERIOD = Duration.ofDays(7);

        public enum Status { ONLINE, GRACE }

        public static final class GraceExpiredException extends IOException {
            private static final long serialVersionUID = 1L;

            public GraceExpiredException(String message) {
                super(message);
            }
        }

        private final Path stateFile;

        public GraceTracker(Path stateFile) {
            this.stateFile = stateFile;
        }

        /** 記錄一次成功連線（持久化 lastSuccess）。 */
        public void recordSuccess(Instant now) throws IOException {
            if (stateFile.getParent() != null) {
                Files.createDirectories(stateFile.getParent());
            }
            Files.writeString(stateFile, now.toString());
        }

        /** 上次成功連線時間；無紀錄或格式損壞回 null。 */
        public Instant lastSuccess() {
            try {
                if (!Files.exists(stateFile)) return null;
                return Instant.parse(Files.readString(stateFile).trim());
            } catch (Exception e) {
                return null;
            }
        }

        /**
         * 離線檢查：距 lastSuccess 在寬限期內（含）回 GRACE；
         * 逾限或無紀錄拋 GraceExpiredException。
         */
        public Status checkOffline(Instant now) throws GraceExpiredException {
            Instant last = lastSuccess();
            if (last == null) {
                throw new GraceExpiredException(
                        "從未成功連線系統伺服器，無離線寬限，授權狀態無法確認");
            }
            if (Duration.between(last, now).compareTo(GRACE_PERIOD) > 0) {
                throw new GraceExpiredException(
                        "系統伺服器離線已逾 7 天寬限期（上次成功連線 " + last
                                + "），須恢復連線後再繼續");
            }
            return Status.GRACE;
        }

        /** 連線成功路徑：更新 lastSuccess 並回 ONLINE。 */
        public Status recordOnline(Instant now) throws IOException {
            recordSuccess(now);
            return Status.ONLINE;
        }
    }
}
