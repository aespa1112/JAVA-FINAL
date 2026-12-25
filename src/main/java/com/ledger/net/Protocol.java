package com.ledger.net;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Socket 三層架構協定層（Batch AK，依 docs/socket-architecture-design.md §3）。
 *
 * <p>幀格式：{@code [payloadLen:int][msgType:short][requestId:int][payload]}，
 * payloadLen 不含標頭，上限 1 MiB（檔案分塊屬後續批次，單幀不載全檔）。
 * requestId 由工作站遞增，伺服器回應原樣帶回；伺服器主動推送 requestId=0。
 * 沿用 Idol-Market-Maker 長度前綴骨架與「結構錯誤斷線、業務錯誤回錯誤碼」分工，
 * payload 改為鍵值結構編碼（見 {@link Payload}），字串 UTF-8 標準編碼。
 * 金額一律 int64 minor units（分），禁止浮點。不使用 Java 原生序列化。</p>
 */
public final class Protocol {

    private Protocol() {
    }

    /** 協定版本：major 不同拒絕連線，minor 不同以未知欄位跳過相容。 */
    public static final int VERSION_MAJOR = 1;
    public static final int VERSION_MINOR = 0;

    public static final int HEADER_BYTES = 10;
    public static final int MAX_PAYLOAD = 1024 * 1024;

    // ---- 訊息類型（分組編號，實作期定版；未接通操作不編號）----
    // 連線／認證組 1xx
    public static final int MSG_HELLO = 101;
    public static final int MSG_HELLO_RESULT = 102;
    public static final int MSG_LOGIN = 103;
    public static final int MSG_LOGIN_RESULT = 104;
    public static final int MSG_LOGOUT = 105;
    public static final int MSG_HEARTBEAT = 106;
    public static final int MSG_PUSH = 107;
    // 唯讀查詢組 2xx（本批接通）
    public static final int MSG_WHOAMI = 201;
    public static final int MSG_ACCOUNT_LIST = 202;
    // 工作站管理組 3xx（客戶伺服器，ADMIN 操作／CHECKER 唯讀）
    public static final int MSG_WORKSTATION_LIST = 301;
    public static final int MSG_FORCE_LOGOUT = 302;
    // 寫入操作組 4xx（AL 批接通）
    public static final int MSG_VOUCHER_CREATE_DRAFT = 401;
    public static final int MSG_VOUCHER_UPDATE_DRAFT = 402;
    public static final int MSG_VOUCHER_VOID_DRAFT = 403;
    public static final int MSG_VOUCHER_DELETE_DRAFT = 404;
    public static final int MSG_VOUCHER_POST = 405;
    public static final int MSG_VOUCHER_REVERSE = 406;
    public static final int MSG_VOUCHER_LIST = 407;
    public static final int MSG_VOUCHER_GET = 408;
    public static final int MSG_PERIOD_CLOSE = 409;
    public static final int MSG_PERIOD_REOPEN = 410;
    public static final int MSG_YEAR_END_DRAFT = 411;
    public static final int MSG_BACKUP_TRIGGER = 412;
    public static final int MSG_ACCOUNT_CREATE = 413;
    public static final int MSG_COMPANY_NAME = 414;
    // 長尾操作組 415-435（AO 批接通，見 Operations）
    public static final int MSG_REPORT_QUERY = 415;
    public static final int MSG_TAX_EXPORT = 416;
    public static final int MSG_NOTE_LIST = 417;
    public static final int MSG_NOTE_SAVE = 418;
    public static final int MSG_ASSET_LIST = 419;
    public static final int MSG_ASSET_ACQUIRE = 420;
    public static final int MSG_ASSET_DISPOSE = 421;
    public static final int MSG_ASSET_RETIRE = 422;
    public static final int MSG_ASSET_DEPRECIATE = 423;
    public static final int MSG_USER_LIST = 424;
    public static final int MSG_USER_CREATE = 425;
    public static final int MSG_USER_SET_ENABLED = 426;
    public static final int MSG_DESTRUCTION_LIST = 427;
    public static final int MSG_DESTRUCTION_REQUEST = 428;
    public static final int MSG_DESTRUCTION_APPROVE = 429;
    public static final int MSG_DESTRUCTION_CANCEL = 430;
    public static final int MSG_DESTRUCTION_EXECUTE = 431;
    public static final int MSG_TENANT_LIST_LOCAL = 432;
    public static final int MSG_TENANT_GRANT = 433;
    public static final int MSG_TENANT_REVOKE = 434;
    public static final int MSG_TENANT_GRANT_USER = 435;
    // 客戶伺服器後台組 436-438（AZ 批：伺服器資訊／備份狀態／系統連結狀態，
    // ADMIN／CHECKER 唯讀，伺服器強制；不回傳任何密碼／token）
    public static final int MSG_SERVER_INFO = 436;
    public static final int MSG_BACKUP_STATUS = 437;
    public static final int MSG_SYSTEM_LINK_STATUS = 438;
    // 檔案傳輸組 5xx（AL 批）
    public static final int MSG_FILE_BEGIN = 501;
    public static final int MSG_FILE_CHUNK = 502;
    public static final int MSG_FILE_END = 503;
    public static final int MSG_ATTACHMENT_LIST = 504;
    public static final int MSG_ATTACHMENT_DOWNLOAD = 505;
    // 系統伺服器組 6xx（AN 批：租戶狀態／更新推送／後台管理）
    public static final int MSG_TENANT_LIST = 601;
    public static final int MSG_TENANT_SET_STATUS = 602;
    public static final int MSG_RELEASE_PUBLISH = 603;
    public static final int MSG_RELEASE_LIST = 604;
    public static final int MSG_NODE_HEARTBEAT = 605;
    public static final int MSG_UPDATE_CHECK = 606;
    public static final int MSG_UPDATE_DOWNLOAD = 607;
    public static final int MSG_NODE_LIST = 608;
    // 更新包分塊上傳發布（AO 批；舊單包 MSG_RELEASE_PUBLISH 保留相容）
    public static final int MSG_RELEASE_PUBLISH_BEGIN = 609;
    public static final int MSG_RELEASE_PUBLISH_CHUNK = 610;
    public static final int MSG_RELEASE_PUBLISH_END = 611;
    // 通用回應
    public static final int MSG_RESPONSE = 900;
    public static final int MSG_ERROR = 901;
    public static final int MSG_WARNING = 902;

    // ---- 錯誤碼分段（設計 §3.7）----
    // 1xxx 協定／結構
    public static final int ERR_PROTOCOL = 1001;
    public static final int ERR_VERSION_MISMATCH = 1002;
    public static final int ERR_UNKNOWN_MESSAGE = 1003;
    public static final int ERR_MALFORMED_PAYLOAD = 1004;
    // 2xxx 認證／session
    public static final int ERR_UNAUTHENTICATED = 2001;
    public static final int ERR_BAD_CREDENTIALS = 2002;
    public static final int ERR_SESSION_EXPIRED = 2003;
    // Batch BA：租戶停用／系統伺服器不可達且離線寬限（7 天）已逾，
    // 拒絕新登入（既有 session 不受影響）
    public static final int ERR_TENANT_GRACE_EXPIRED = 2004;
    // 3xxx 權限／職責分離
    public static final int ERR_FORBIDDEN = 3001;
    // 4xxx 業務規則
    public static final int ERR_BUSINESS = 4001;
    public static final int ERR_WARNING_CONFIRM_INVALID = 4002;
    // 5xxx 伺服器內部
    public static final int ERR_INTERNAL = 5001;

    // ---- 通用 payload 欄位編號 ----
    public static final int F_STATUS = 1;        // long：0 成功
    public static final int F_ERROR_CODE = 2;    // long
    public static final int F_MESSAGE = 3;       // string（不回顯個資值）
    public static final int F_SESSION_TOKEN = 4; // string
    public static final int F_VERSION_MAJOR = 5; // long
    public static final int F_VERSION_MINOR = 6; // long
    public static final int F_SERVER_NAME = 7;   // string
    public static final int F_USERNAME = 8;      // string
    public static final int F_DISPLAY_NAME = 9;  // string
    public static final int F_ROLE = 10;         // string
    public static final int F_WARNING_TOKEN = 11; // string
    public static final int F_CONFIRM_TOKEN = 12; // string（警告確認重送）
    public static final int F_PUSH_KIND = 13;    // string
    public static final int F_CONFIRM = 14;      // bool：敏感操作二次確認（AO 批 §9 預設）
    // 帳號／科目等操作欄位自 100 起，由各操作定義（見 CustomerServer）

    /** 一個完整幀。 */
    public record Frame(int msgType, int requestId, byte[] payload) {
    }

    /** 協定結構錯誤：伺服器據此斷線（不回業務錯誤碼）。 */
    public static class ProtocolException extends IOException {
        private static final long serialVersionUID = 1L;

        public ProtocolException(String message) {
            super(message);
        }
    }

    public static void writeFrame(OutputStream out, int msgType, int requestId, byte[] payload)
            throws IOException {
        if (payload == null) payload = new byte[0];
        if (payload.length > MAX_PAYLOAD) {
            throw new IllegalArgumentException("payload 超過上限: " + payload.length);
        }
        DataOutputStream dos = out instanceof DataOutputStream d ? d : new DataOutputStream(out);
        dos.writeInt(payload.length);
        dos.writeShort(msgType);
        dos.writeInt(requestId);
        dos.write(payload);
        dos.flush();
    }

    /** 讀一幀；對端正常關閉回 null；結構錯誤拋 ProtocolException。 */
    public static Frame readFrame(InputStream in) throws IOException {
        DataInputStream dis = in instanceof DataInputStream d ? d : new DataInputStream(in);
        int len;
        try {
            len = dis.readInt();
        } catch (EOFException e) {
            return null;
        }
        if (len < 0 || len > MAX_PAYLOAD) {
            throw new ProtocolException("payloadLen 不合法: " + len);
        }
        int msgType = dis.readUnsignedShort();
        int requestId = dis.readInt();
        byte[] payload = dis.readNBytes(len);
        if (payload.length < len) {
            throw new ProtocolException("payload 不完整: " + payload.length + "/" + len);
        }
        return new Frame(msgType, requestId, payload);
    }
}
