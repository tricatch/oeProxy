package tricatch.oe.proxy.event;

import tricatch.oe.proxy.http.io.HeaderLines;
import tricatch.oe.proxy.http.io.HttpStream;

/**
 * HTTP event for queue processing
 * Created from HTTP request/response, flows through EventQueue → WorkerPool → IP Subscriber / DropConsumer
 */
public class HttpEvent {

    private String clientId;               // Client IP identifier
    private String rid;                    // Request ID
    private HttpEventType type;            // Event type
    private HeaderLines headers;           // Headers (for REQ_HEADER, RES_HEADER)
    private byte[] body;                   // Body data (for REQ_BODY, RES_BODY)
    private long timestamp;                // Event occurrence time
    private HttpStream httpStream;         // Body stream type (CHUNKED, CONTENT_LENGTH, etc.)
    private Integer opcode;                 // WebSocket opcode (for WS_FRAME)
    private String wsDirection;            // WebSocket direction: "REQ" or "RES" (for WS_FRAME)
    private java.util.List<String> rules;  // Labels of the rewrite rules applied (for REQ_REWRITE, RES_REWRITE)
    private String note;                   // Why a rule's change was not made, or null (for REQ_REWRITE, RES_REWRITE)
    private boolean mocked;                // RES_REWRITE: the rules answered, the request did not go upstream

    public HttpEvent(String clientId, String rid, HttpEventType type) {
        this.clientId = clientId;
        this.rid = rid;
        this.type = type;
        this.timestamp = System.currentTimeMillis();
    }

    public String getClientId() {
        return clientId;
    }

    public void setClientId(String clientId) {
        this.clientId = clientId;
    }

    public String getRid() {
        return rid;
    }

    public void setRid(String rid) {
        this.rid = rid;
    }

    public HttpEventType getType() {
        return type;
    }

    public void setType(HttpEventType type) {
        this.type = type;
    }

    public HeaderLines getHeaders() {
        return headers;
    }

    public void setHeaders(HeaderLines headers) {
        this.headers = headers;
    }

    public byte[] getBody() {
        return body;
    }

    public void setBody(byte[] body) {
        this.body = body;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(long timestamp) {
        this.timestamp = timestamp;
    }

    public HttpStream getHttpStream() {
        return httpStream;
    }

    public void setHttpStream(HttpStream httpStream) {
        this.httpStream = httpStream;
    }

    public Integer getOpcode() {
        return opcode;
    }

    public void setOpcode(Integer opcode) {
        this.opcode = opcode;
    }

    public String getWsDirection() {
        return wsDirection;
    }

    public void setWsDirection(String wsDirection) {
        this.wsDirection = wsDirection;
    }

    public java.util.List<String> getRules() {
        return rules;
    }

    public void setRules(java.util.List<String> rules) {
        this.rules = rules;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public boolean isMocked() {
        return mocked;
    }

    public void setMocked(boolean mocked) {
        this.mocked = mocked;
    }
}
