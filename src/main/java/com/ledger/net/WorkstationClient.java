package com.ledger.net;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 工作站端 client 函式庫（Batch AK，設計 §2.1）：TLS 連線＋指紋釘選、
 * HELLO 版本協商、登入取得 session token、請求／回應（requestId 對應）、
 * 伺服器推送接收骨架。本批不改現有 JavaFX UI 行為，UI 改接屬後續批次。
 * 斷線不能記帳（核准預設）：無離線暫存，連線中斷即請求失敗。
 */
public final class WorkstationClient implements AutoCloseable {

    /** 伺服器回錯誤碼時拋出；工作站依碼顯示訊息，不解析訊息字串做邏輯判斷。 */
    public static final class RemoteException extends IOException {
        private static final long serialVersionUID = 1L;
        public final int errorCode;

        public RemoteException(int errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }
    }

    /** 警告待確認回應：呼叫端呈現後以 confirm 重送同一請求。 */
    public record Warning(int warningCode, String message, String warningToken) {
    }

    private final SSLSocket socket;
    private final AtomicInteger nextRequestId = new AtomicInteger(1);
    private final Map<Integer, CompletableFuture<Protocol.Frame>> pending = new ConcurrentHashMap<>();
    private final Map<Integer, java.util.List<byte[]>> streamChunks = new ConcurrentHashMap<>();
    private final Map<Integer, Map<String, java.util.List<byte[]>>> streamFiles =
            new ConcurrentHashMap<>();
    private final Object writeLock = new Object();
    private volatile String sessionToken;
    private volatile Consumer<String> pushListener = kind -> { };
    private volatile boolean open = true;

    private final java.util.concurrent.ScheduledExecutorService keepAlive =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "workstation-client-keepalive");
                t.setDaemon(true);
                return t;
            });

    private WorkstationClient(SSLSocket socket) {
        this.socket = socket;
        Thread reader = new Thread(this::readLoop, "workstation-client-reader");
        reader.setDaemon(true);
        reader.start();
        // Batch AV 第 4 項：60 秒心跳保活，配合伺服器 180 秒讀取逾時
        // 釋放殭屍連線；心跳不刷新 session 閒置計時（伺服器端不更新 lastSeen）。
        keepAlive.scheduleWithFixedDelay(() -> {
            if (!open) return;
            try {
                heartbeat();
            } catch (Exception ignored) {
                // 連線已斷，reader 執行緒會收尾
            }
        }, 60, 60, TimeUnit.SECONDS);
    }

    /**
     * 連線並完成 HELLO。
     *
     * @param fingerprintAcceptor 指紋核准判斷：已釘選比對釘選值；
     *                            首次連線（TOFU）由呼叫端呈現指紋供人工確認後回 true
     */
    public static WorkstationClient connect(String host, int port,
                                            Predicate<String> fingerprintAcceptor) throws IOException {
        SSLContext ctx = TlsSupport.clientContext(fingerprintAcceptor);
        SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket(host, port);
        socket.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
        socket.startHandshake();
        WorkstationClient client = new WorkstationClient(socket);
        try {
            client.request(Protocol.MSG_HELLO, Payload.create()
                    .putLong(Protocol.F_VERSION_MAJOR, Protocol.VERSION_MAJOR)
                    .putLong(Protocol.F_VERSION_MINOR, Protocol.VERSION_MINOR));
            return client;
        } catch (IOException e) {
            client.close();
            throw e;
        }
    }

    public void setPushListener(Consumer<String> listener) {
        this.pushListener = listener != null ? listener : kind -> { };
    }

    /** 登入；成功後 token 由本物件保管並自動附於後續請求。不傳操作者名稱做身分判斷。 */
    public Payload login(String username, String password) throws IOException {
        Payload result = request(Protocol.MSG_LOGIN, Payload.create()
                .putString(Protocol.F_USERNAME, username)
                .putString(CustomerServer.F_PASSWORD, password));
        sessionToken = result.getString(Protocol.F_SESSION_TOKEN);
        if (sessionToken == null) throw new IOException("登入回應缺 session token");
        return result;
    }

    public void logout() throws IOException {
        try {
            request(Protocol.MSG_LOGOUT, Payload.create());
        } finally {
            sessionToken = null;
        }
    }

    public Payload heartbeat() throws IOException {
        return request(Protocol.MSG_HEARTBEAT, Payload.create());
    }

    /**
     * 送請求並等回應。自動附 session token（若已登入）。
     * 回 MSG_WARNING 時拋 {@link WarningException} 攜警告憑證，
     * 呼叫端確認後以 {@link #confirmAndResend} 重送。
     */
    public Payload request(int msgType, Payload payload) throws IOException {
        Payload req = payload.copy();
        if (sessionToken != null && !req.has(Protocol.F_SESSION_TOKEN)) {
            req.putString(Protocol.F_SESSION_TOKEN, sessionToken);
        }
        Protocol.Frame frame = sendAndWait(msgType, req);
        return switch (frame.msgType()) {
            case Protocol.MSG_RESPONSE, Protocol.MSG_HELLO_RESULT, Protocol.MSG_LOGIN_RESULT ->
                    Payload.decode(frame.payload());
            case Protocol.MSG_WARNING -> {
                Payload w = Payload.decode(frame.payload());
                throw new WarningException(new Warning(
                        (int) w.getLongOr(Protocol.F_ERROR_CODE, 0),
                        w.getString(Protocol.F_MESSAGE),
                        w.getString(Protocol.F_WARNING_TOKEN)));
            }
            case Protocol.MSG_ERROR -> {
                Payload e = Payload.decode(frame.payload());
                throw new RemoteException((int) e.getLongOr(Protocol.F_ERROR_CODE, Protocol.ERR_INTERNAL),
                        e.getString(Protocol.F_MESSAGE));
            }
            default -> throw new IOException("未知回應訊息類型: " + frame.msgType());
        };
    }

    /** 警告確認後以原 payload＋確認憑證重送。 */
    public Payload confirmAndResend(int msgType, Payload originalPayload, Warning warning)
            throws IOException {
        Payload req = originalPayload.copy()
                .putString(Protocol.F_CONFIRM_TOKEN, warning.warningToken());
        return request(msgType, req);
    }

    public static final class WarningException extends IOException {
        private static final long serialVersionUID = 1L;
        public final Warning warning;

        public WarningException(Warning warning) {
            super(warning.message());
            this.warning = warning;
        }
    }

    /** 檔案分塊上傳（附件或簽名圖）：BEGIN→CHUNK×n→END，伺服器驗雜湊後落地。回附件／簽名 id。 */
    public long uploadFile(String target, java.nio.file.Path file) throws IOException {
        byte[] all = java.nio.file.Files.readAllBytes(file);
        return uploadBytes(target, file.getFileName().toString(), all);
    }

    public long uploadBytes(String target, String fileName, byte[] all) throws IOException {
        Payload begin = request(Protocol.MSG_FILE_BEGIN, Payload.create()
                .putString(Operations.F_TARGET, target)
                .putString(Operations.F_FILE_NAME, fileName)
                .putLong(Operations.F_TOTAL_LEN, all.length)
                .putString(Operations.F_SHA256, UpdateManager.sha256Hex(all)));
        String uploadId = begin.getString(Operations.F_UPLOAD_ID);
        int seq = 0;
        for (int pos = 0; pos < all.length; pos += 256 * 1024) {
            int len = Math.min(256 * 1024, all.length - pos);
            byte[] chunk = new byte[len];
            System.arraycopy(all, pos, chunk, 0, len);
            request(Protocol.MSG_FILE_CHUNK, Payload.create()
                    .putString(Operations.F_UPLOAD_ID, uploadId)
                    .putLong(Operations.F_CHUNK_SEQ, seq++)
                    .putBytes(Operations.F_CHUNK_DATA, chunk));
        }
        Payload end = request(Protocol.MSG_FILE_END, Payload.create()
                .putString(Operations.F_UPLOAD_ID, uploadId));
        return end.getLongOr(Operations.F_ATTACHMENT_ID, -1);
    }

    /** 附件下載：收串流分塊、核對總長與 SHA-256 後回傳 bytes。 */
    public byte[] downloadAttachment(long attachmentId) throws IOException {
        return downloadStream(Protocol.MSG_ATTACHMENT_DOWNLOAD,
                Payload.create().putLong(Operations.F_ATTACHMENT_ID, attachmentId));
    }

    private volatile Payload lastDownloadMeta;

    public Payload lastDownloadMeta() {
        return lastDownloadMeta;
    }

    /** 通用串流下載：送請求、收 MSG_FILE_CHUNK 分塊、核對總長與 SHA-256。 */
    public byte[] downloadStream(int msgType, Payload requestPayload) throws IOException {
        int requestId = nextRequestId.getAndIncrement();
        java.util.List<byte[]> chunks = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        streamChunks.put(requestId, chunks);
        try {
            Payload req = requestPayload.copy();
            if (sessionToken != null) req.putString(Protocol.F_SESSION_TOKEN, sessionToken);
            CompletableFuture<Protocol.Frame> future = new CompletableFuture<>();
            pending.put(requestId, future);
            synchronized (writeLock) {
                Protocol.writeFrame(socket.getOutputStream(), msgType, requestId, req.encode());
            }
            Protocol.Frame frame = future.get(60, TimeUnit.SECONDS);
            if (frame.msgType() == Protocol.MSG_ERROR) {
                Payload e = Payload.decode(frame.payload());
                throw new RemoteException((int) e.getLongOr(Protocol.F_ERROR_CODE, Protocol.ERR_INTERNAL),
                        e.getString(Protocol.F_MESSAGE));
            }
            Payload meta = Payload.decode(frame.payload());
            lastDownloadMeta = meta;
            synchronized (chunks) {
                return assembleDownload(chunks, meta.getLongOr(Operations.F_TOTAL_LEN, -1),
                        meta.getString(Operations.F_SHA256));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("下載中斷", e);
        } catch (java.util.concurrent.ExecutionException | TimeoutException e) {
            throw new IOException("下載失敗", e);
        } finally {
            streamChunks.remove(requestId);
            pending.remove(requestId);
        }
    }

    /**
     * 多檔串流下載（AO 批稅務匯出等）：依每塊 F_FILE_NAME 分檔收集，
     * 並以最終 response 的 F_FILE_LINE（fileName|totalLen|sha256）逐檔核對。
     */
    public Map<String, byte[]> downloadFiles(int msgType, Payload requestPayload)
            throws IOException {
        int requestId = nextRequestId.getAndIncrement();
        Map<String, java.util.List<byte[]>> byFile = new ConcurrentHashMap<>();
        streamFiles.put(requestId, byFile);
        try {
            Payload req = requestPayload.copy();
            if (sessionToken != null) req.putString(Protocol.F_SESSION_TOKEN, sessionToken);
            CompletableFuture<Protocol.Frame> future = new CompletableFuture<>();
            pending.put(requestId, future);
            synchronized (writeLock) {
                Protocol.writeFrame(socket.getOutputStream(), msgType, requestId, req.encode());
            }
            Protocol.Frame frame = future.get(60, TimeUnit.SECONDS);
            if (frame.msgType() == Protocol.MSG_ERROR) {
                Payload e = Payload.decode(frame.payload());
                throw new RemoteException((int) e.getLongOr(Protocol.F_ERROR_CODE,
                        Protocol.ERR_INTERNAL), e.getString(Protocol.F_MESSAGE));
            }
            Payload meta = Payload.decode(frame.payload());
            lastDownloadMeta = meta;
            Map<String, byte[]> out = new java.util.LinkedHashMap<>();
            for (String line : meta.getStrings(Operations.F_FILE_LINE)) {
                String[] parts = line.split("\\|", 3);
                if (parts.length < 3) {
                    throw new IOException("下載檔案清單格式錯誤");
                }
                String name = parts[0];
                long total;
                try {
                    total = Long.parseLong(parts[1]);
                } catch (NumberFormatException e) {
                    throw new IOException("下載檔案總長格式錯誤: " + name, e);
                }
                java.util.List<byte[]> chunks = byFile.getOrDefault(name, java.util.List.of());
                synchronized (chunks) {
                    out.put(name, assembleDownload(chunks, total, parts[2]));
                }
            }
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("下載中斷", e);
        } catch (java.util.concurrent.ExecutionException | TimeoutException e) {
            throw new IOException("下載失敗", e);
        } finally {
            streamFiles.remove(requestId);
            pending.remove(requestId);
        }
    }

    /**
     * 下載組裝（Batch AS 健檢 P2）：先驗總長邊界（total &gt;= 0 且可配置）與
     * 每塊不越界，異常回應轉 IOException，不拋 NegativeArraySize／
     * ArrayIndexOutOfBounds 等未檢例外；最後核對總長與 SHA-256。
     */
    static byte[] assembleDownload(java.util.List<byte[]> chunks, long total,
                                   String expectedSha256) throws IOException {
        if (total < 0 || total > Integer.MAX_VALUE - 8) {
            throw new IOException("下載檔案總長不合法: " + total);
        }
        byte[] all = new byte[(int) total];
        int pos = 0;
        for (byte[] c : chunks) {
            if (c == null || pos + c.length > total) {
                throw new IOException("下載分塊超出宣告總長");
            }
            System.arraycopy(c, 0, all, pos, c.length);
            pos += c.length;
        }
        if (pos != total || expectedSha256 == null
                || !UpdateManager.sha256Hex(all).equalsIgnoreCase(expectedSha256)) {
            throw new IOException("下載檔案核對失敗");
        }
        return all;
    }

    private Protocol.Frame sendAndWait(int msgType, Payload payload) throws IOException {
        if (!open) throw new IOException("連線已關閉");
        int requestId = nextRequestId.getAndIncrement();
        CompletableFuture<Protocol.Frame> future = new CompletableFuture<>();
        pending.put(requestId, future);
        try {
            synchronized (writeLock) {
                Protocol.writeFrame(socket.getOutputStream(), msgType, requestId, payload.encode());
            }
            return future.get(30, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new IOException("請求逾時 msgType=" + msgType, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("請求中斷", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IOException("連線中斷", e.getCause());
        } finally {
            pending.remove(requestId);
        }
    }

    private void readLoop() {
        try {
            while (open) {
                Protocol.Frame frame = Protocol.readFrame(socket.getInputStream());
                if (frame == null) break;
                if (frame.msgType() == Protocol.MSG_PUSH && frame.requestId() == 0) {
                    Payload p = Payload.decode(frame.payload());
                    pushListener.accept(p.getString(Protocol.F_PUSH_KIND));
                    continue;
                }
                if (frame.msgType() == Protocol.MSG_FILE_CHUNK) {
                    Payload chunkPayload = Payload.decode(frame.payload());
                    byte[] data = chunkPayload.getBytes(Operations.F_CHUNK_DATA);
                    java.util.List<byte[]> list = streamChunks.get(frame.requestId());
                    if (list != null && data != null) list.add(data);
                    Map<String, java.util.List<byte[]>> byFile = streamFiles.get(frame.requestId());
                    if (byFile != null && data != null) {
                        String name = chunkPayload.getString(Operations.F_FILE_NAME);
                        byFile.computeIfAbsent(name == null ? "" : name,
                                k -> java.util.Collections.synchronizedList(
                                        new java.util.ArrayList<>())).add(data);
                    }
                    continue;
                }
                CompletableFuture<Protocol.Frame> future = pending.remove(frame.requestId());
                if (future != null) future.complete(frame);
            }
        } catch (IOException ignored) {
            // 連線結束，pending 請求於 finally 統一失敗
        } finally {
            open = false;
            pending.values().forEach(f -> f.completeExceptionally(new IOException("連線已關閉")));
            pending.clear();
        }
    }

    @Override
    public void close() {
        keepAlive.shutdownNow();
        open = false;
        try { socket.close(); } catch (IOException ignored) { }
    }
}
