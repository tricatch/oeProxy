package tricatch.oe.proxy.rewrite;

import tricatch.oe.proxy.http.io.HeaderLines;

/**
 * One header change of a rule: {@code "Name: value"} sets the header (replacing every line of that
 * name), {@code "--Name"} removes it.
 *
 * @param name  the header name
 * @param value the value to set, or null to remove the header
 */
public record HeaderOp(String name, String value) {

    public boolean removes() {
        return value == null;
    }

    void apply(HeaderLines headers) {
        if (value == null) headers.removeHeadersNamed(name);
        else headers.setHeaderLine(name + ": " + value);
    }

    @Override
    public String toString() {
        return value == null ? "--" + name : name + ": " + value;
    }
}
