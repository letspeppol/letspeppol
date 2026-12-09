package org.letspeppol.proxy.dto;

/** Null fields in an update leave the corresponding provider setting unchanged. */
public record PeppolSettings(Boolean receiveDocuments, String receivingSmpUrl, Boolean receivingSetupRequired) {
    public PeppolSettings(Boolean receiveDocuments, String receivingSmpUrl) {
        this(receiveDocuments, receivingSmpUrl, null);
    }

    public PeppolSettings(Boolean receiveDocuments) {
        this(receiveDocuments, null);
    }
}
