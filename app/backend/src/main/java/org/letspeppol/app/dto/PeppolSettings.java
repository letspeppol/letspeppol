package org.letspeppol.app.dto;

public record PeppolSettings(Boolean receiveDocuments, String receivingSmpUrl, Boolean receivingSetupRequired) {
    public PeppolSettings(Boolean receiveDocuments, String receivingSmpUrl) {
        this(receiveDocuments, receivingSmpUrl, null);
    }

    public PeppolSettings(Boolean receiveDocuments) {
        this(receiveDocuments, null);
    }
}
