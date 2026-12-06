package tricatch.oe.proxy.event;

/**
 * HTTP event type enumeration
 */
public enum HttpEventType {
    REQ_HEADER,    // REQ header read complete
    REQ_BODY,      // REQ body read complete
    RES_HEADER,    // RES header read complete
    RES_BODY,      // RES body read complete
    WS_FRAME,      // WebSocket frame (per-frame event)
    REQ_REWRITE,   // REQ headers as rewrite rules changed them, before they went upstream
    RES_REWRITE    // RES headers as rewrite rules changed them, before they went to the client
}
