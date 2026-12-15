package com.paymentledger.version;

/** The request named an API version that does not exist. */
public class InvalidVersionException extends RuntimeException {

    public InvalidVersionException(String requested) {
        super("unknown API version");
    }
}
