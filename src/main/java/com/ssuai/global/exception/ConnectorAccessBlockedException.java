package com.ssuai.global.exception;

/**
 * The source site answered, but refuses to serve this server (for example by returning a placeholder
 * page to data-centre networks). Unlike {@link ConnectorUnavailableException} this is not transient,
 * so callers should tell the user to use the source site directly instead of retrying.
 */
public class ConnectorAccessBlockedException extends ConnectorException {

    public ConnectorAccessBlockedException() {
        super(ErrorCode.SOURCE_ACCESS_BLOCKED);
    }
}
