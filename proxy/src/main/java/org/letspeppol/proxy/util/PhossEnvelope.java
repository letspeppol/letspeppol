package org.letspeppol.proxy.util;

import org.letspeppol.proxy.model.DocumentType;
import org.letspeppol.proxy.model.UblDocument;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.StringReader;
import java.io.StringWriter;
import java.time.Instant;

/** Wraps outbound BIS invoices and validates supported inbound billing documents. */
public final class PhossEnvelope {
    public static final String SBD = "http://www.unece.org/cefact/namespaces/StandardBusinessDocumentHeader";
    public static final String INVOICE_NS = PhossDocumentProfile.INVOICE.namespace();
    public static final String CUSTOMIZATION = PhossDocumentProfile.INVOICE.customization();
    public static final String DOCUMENT_ID = PhossDocumentProfile.INVOICE.documentId();
    public static final String PROCESS_ID = PhossDocumentProfile.INVOICE.processId();
    private static final String CBC = "urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2";

    private PhossEnvelope() {}

    public static Document parse(String xml) throws Exception {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setAttribute("jdk.xml.maxElementDepth", "256");
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        var builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new DefaultHandler());
        return builder.parse(new InputSource(new StringReader(xml)));
    }

    public static String create(UblDocument source, String instanceId, Instant created, String country) {
        try {
            if (source.getType() != DocumentType.INVOICE || UblParser.parseDocumentType(source.getUbl()) != DocumentType.INVOICE) {
                throw new IllegalArgumentException("PHOSS currently supports BIS Billing Invoice only");
            }
            var ubl = parse(source.getUbl());
            Element invoice = ubl.getDocumentElement();
            if (!INVOICE_NS.equals(invoice.getNamespaceURI()) || !"Invoice".equals(invoice.getLocalName())
                    || !CUSTOMIZATION.equals(text(invoice, "CustomizationID"))
                    || !PROCESS_ID.equals(text(invoice, "ProfileID"))) {
                throw new IllegalArgumentException("Unsupported PHOSS invoice metadata");
            }
            var parties = UblParser.parsePeppolParties(source.getUbl());
            if (!source.getOwnerPeppolId().equals(parties.sender())
                    || !source.getPartnerPeppolId().equals(parties.receiver())) {
                throw new IllegalArgumentException("PHOSS envelope parties must match UBL endpoints");
            }
            requireParticipant(parties.sender());
            requireParticipant(parties.receiver());
            if (country == null || !country.matches("[A-Z]{2}")) {
                throw new IllegalArgumentException("PHOSS requires a two-letter C1 country");
            }
            Document sbd = parse("<StandardBusinessDocument xmlns=\"" + SBD + "\"/>");
            Element root = sbd.getDocumentElement();
            Element header = add(root, "StandardBusinessDocumentHeader", null);
            add(header, "HeaderVersion", "1.0");
            for (String role : new String[]{"Sender", "Receiver"}) {
                Element id = add(add(header, role, null), "Identifier",
                        role.equals("Sender") ? parties.sender() : parties.receiver());
                id.setAttribute("Authority", "iso6523-actorid-upis");
            }
            Element identification = add(header, "DocumentIdentification", null);
            add(identification, "Standard", INVOICE_NS);
            add(identification, "TypeVersion", "2.1");
            add(identification, "InstanceIdentifier", instanceId);
            add(identification, "Type", "Invoice");
            add(identification, "CreationDateAndTime", created.toString());
            Element scopes = add(header, "BusinessScope", null);
            scope(scopes, "DOCUMENTID", DOCUMENT_ID, "busdox-docid-qns");
            scope(scopes, "PROCESSID", PROCESS_ID, "cenbii-procid-ubl");
            scope(scopes, "COUNTRY_C1", country, null);
            root.appendChild(sbd.importNode(invoice, true));
            return serialize(root);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            // Do not echo the invoice, endpoints or XML parser diagnostics to callers/logs.
            throw new IllegalArgumentException("Cannot construct PHOSS invoice envelope");
        }
    }

    /** PHOSS handles AS4 security; bind its downloaded SBD to the polled identity and local inbox owner. */
    public static String extractDocument(String xml, PhossDocumentProfile profile, String instanceId, String sender, String receiver) {
        try {
            Element root = parse(xml).getDocumentElement();
            if (!SBD.equals(root.getNamespaceURI()) || !"StandardBusinessDocument".equals(root.getLocalName())) {
                throw new IllegalArgumentException();
            }
            Element header = child(root, SBD, "StandardBusinessDocumentHeader");
            Element payload = child(root, profile.namespace(), profile.root());
            if (!instanceId.equals(child(child(header, SBD, "DocumentIdentification"), SBD, "InstanceIdentifier").getTextContent().trim())
                    || !sender.equals(child(child(header, SBD, "Sender"), SBD, "Identifier").getTextContent().trim())
                    || !receiver.equals(child(child(header, SBD, "Receiver"), SBD, "Identifier").getTextContent().trim())
                    || !profile.customization().equals(text(payload, "CustomizationID"))
                    || !profile.processId().equals(text(payload, "ProfileID"))) {
                throw new IllegalArgumentException();
            }
            String ubl = serialize(payload);
            var parties = UblParser.parsePeppolParties(ubl);
            if (UblParser.parseDocumentType(ubl) != profile.type()
                    || !sender.equals(parties.sender()) || !receiver.equals(parties.receiver())) {
                throw new IllegalArgumentException();
            }
            return ubl;
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid or mismatched PHOSS inbound document");
        }
    }

    private static Element child(Element parent, String namespace, String name) {
        Element found = null;
        for (var n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && namespace.equals(e.getNamespaceURI()) && name.equals(e.getLocalName())) {
                if (found != null) throw new IllegalArgumentException();
                found = e;
            }
        }
        if (found == null) throw new IllegalArgumentException();
        return found;
    }

    private static String serialize(Element element) throws Exception {
        var factory = TransformerFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
        var writer = new StringWriter();
        factory.newTransformer().transform(new DOMSource(element), new StreamResult(writer));
        return writer.toString();
    }

    public static void requireParticipant(String id) {
        if (id == null || !id.matches("[0-9]{4}:[A-Za-z0-9._-]{1,128}")) {
            throw new IllegalArgumentException("Invalid PHOSS participant identifier");
        }
    }

    private static String text(Element parent, String name) {
        for (var n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && CBC.equals(e.getNamespaceURI()) && name.equals(e.getLocalName())) {
                return e.getTextContent().trim();
            }
        }
        return "";
    }

    private static Element add(Element parent, String name, String text) {
        Element e = parent.getOwnerDocument().createElementNS(SBD, name);
        if (text != null) e.setTextContent(text);
        parent.appendChild(e);
        return e;
    }

    private static void scope(Element parent, String type, String value, String scheme) {
        Element scope = add(parent, "Scope", null);
        add(scope, "Type", type);
        add(scope, "InstanceIdentifier", value);
        if (scheme != null) add(scope, "Identifier", scheme);
    }
}
