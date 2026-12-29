package tricatch.oe.proxy.exception;

import java.io.IOException;

/** The HTTPS listener could not be opened: the port is taken, not permitted, or the address is not this machine's. */
public class ListenException extends ConfigException {

    public ListenException(String message, IOException cause) {
        super(message, cause);
    }
}
