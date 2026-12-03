/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE and NOTICE files at the root of the source
 * tree and available online at
 *
 * http://www.dspace.org/license/
 */
package org.dspace.identifier.dark;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Ordered results from the Minter's lightweight status endpoint. */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DarkStatusBatchResponse {
    public List<Result> results;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Result {
        public String ark;
        public DarkArkResponse status;
        public Error error;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Error {
        public String code;
        public String message;
        public boolean retryable;
    }
}
