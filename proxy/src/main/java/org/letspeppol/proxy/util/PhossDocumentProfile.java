package org.letspeppol.proxy.util;

import org.letspeppol.proxy.model.DocumentType;

import java.util.Arrays;
import java.util.Optional;

/** Use the same Peppol profiles when registering receivers and importing documents. */
public enum PhossDocumentProfile {
    INVOICE(DocumentType.INVOICE),
    CREDIT_NOTE(DocumentType.CREDIT_NOTE),
    SELF_BILLING_INVOICE(DocumentType.SELF_BILLING_INVOICE),
    SELF_BILLING_CREDIT_NOTE(DocumentType.SELF_BILLING_CREDIT_NOTE);

    private final DocumentType type;
    private final String root;
    private final String profile;

    PhossDocumentProfile(DocumentType type) {
        this.type = type;
        root = type.isInvoice() ? "Invoice" : "CreditNote";
        profile = "urn:fdc:peppol.eu:2017:poacc:" + (type.isSelfBilling() ? "selfbilling" : "billing");
    }

    public DocumentType type() { return type; }
    public String root() { return root; }
    public String namespace() { return "urn:oasis:names:specification:ubl:schema:xsd:" + root + "-2"; }
    public String customization() { return "urn:cen.eu:en16931:2017#compliant#" + profile + ":3.0"; }
    public String documentId() { return namespace() + "::" + root + "##" + customization() + "::2.1"; }
    public String processId() { return profile + ":01:1.0"; }

    public String qualifiedDocumentId() { return "busdox-docid-qns::" + documentId(); }
    public String qualifiedProcessId() { return "cenbii-procid-ubl::" + processId(); }

    public static Optional<PhossDocumentProfile> fromIdentifiers(String document, String process) {
        return Arrays.stream(values()).filter(p -> p.qualifiedDocumentId().equals(document) && p.qualifiedProcessId().equals(process)).findFirst();
    }
}
