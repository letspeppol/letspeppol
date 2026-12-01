package org.letspeppol.kyc.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.interactive.form.PDField;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.letspeppol.kyc.exception.KycErrorCodes;
import org.letspeppol.kyc.exception.KycException;
import org.letspeppol.kyc.model.kbo.Company;
import org.letspeppol.kyc.model.kbo.Director;
import org.letspeppol.kyc.service.signing.ContractFieldWriter;
import org.mockito.InjectMocks;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(MockitoExtension.class)
class SigningServiceContractLayoutTest {

    private static final String POSTAL_CODE = "1000";
    private static final String COMPANY_NUMBER = "1040.700.528";
    private static final String LONG_COMPANY = "Vereniging zonder winstoogmerk Koninklijke Maatschappij voor Dierkunde van Antwerpen en Omstreken";
    private static final String LONG_STREET = "Burgemeester Edouard Van Waeyenberghelaan 123 bus 456";
    private static final String LONG_CITY = "Gent-Sint-Amandsberg-Oostakker";
    private static final String THREE_LINE_COMPANY = LONG_COMPANY + " - Société Royale de Zoologie d'Anvers et Environs";

    private static Map<String, TemplateField> templateFields;

    @InjectMocks
    private SigningService signingService;

    private record TemplateField(int pageIndex, PDRectangle rect) {
    }

    private record PrintedField(String text, Set<Float> fontSizes) {
    }

    @BeforeAll
    static void readTemplateFields() throws IOException {
        templateFields = new LinkedHashMap<>();
        try (InputStream template = SigningService.class.getResourceAsStream(SigningService.LETS_PEPPOL_CONTRACT_TEMPLATE);
             PDDocument document = Loader.loadPDF(template.readAllBytes())) {
            for (PDField field : document.getDocumentCatalog().getAcroForm().getFieldTree()) {
                var widget = field.getWidgets().getFirst();
                templateFields.put(field.getFullyQualifiedName(),
                        new TemplateField(document.getPages().indexOf(widget.getPage()), widget.getRectangle()));
            }
        }
        assertThat(templateFields).containsOnlyKeys("company", "identification", "representative", "title");
    }

    @Test
    void typicalDetailsPrintAtTheTemplateFontSize() throws IOException {
        Map<String, PrintedField> printed = printFields("Example BV", "Main Street 1", "Brussels", "Jan Peeters");

        assertPrintedCompletely(printed, "Example BV", "Main Street 1", "Brussels", "Jan Peeters");
        printed.values().forEach(field -> assertThat(field.fontSizes()).containsOnly(ContractFieldWriter.MAX_FONT_SIZE));
    }

    @Test
    void longCompanyDetailsShrinkUntilTheRepresentativeIsInsideTheField() throws IOException {
        Map<String, PrintedField> printed = printFields(LONG_COMPANY, LONG_STREET, LONG_CITY, "Wout Peter Schattebout");

        assertPrintedCompletely(printed, LONG_COMPANY, LONG_STREET, LONG_CITY, "Wout Peter Schattebout");
        assertThat(withoutWhitespace(printed.get("identification").text()))
                .endsWith(withoutWhitespace("hereby duly represented by her Director, Wout Peter Schattebout;"));
    }

    @Test
    void companyNameNeedingThreeLinesShrinksToStayInsideTheCompanyField() throws IOException {
        Map<String, PrintedField> printed = printFields(THREE_LINE_COMPANY, "Main Street 1", "Brussels", "Jan Peeters");

        assertPrintedCompletely(printed, THREE_LINE_COMPANY, "Main Street 1", "Brussels", "Jan Peeters");
        assertThat(printed.get("company").fontSizes()).allMatch(size -> size < ContractFieldWriter.MAX_FONT_SIZE);
    }

    @Test
    void identificationNeedingMoreLinesThanTheFieldHoldsShrinksToStayInside() throws IOException {
        String street = LONG_STREET + ", Industriepark Noord-Oost, Zone B, Gebouw Carré, Verdieping 4";
        String representative = "Wout Peter Maria Jozef Schattebout-Vandenbroucke de Ghellinck d'Elseghem";

        Map<String, PrintedField> printed = printFields(THREE_LINE_COMPANY, street, LONG_CITY, representative);

        assertPrintedCompletely(printed, THREE_LINE_COMPANY, street, LONG_CITY, representative);
        assertThat(printed.get("identification").fontSizes()).allMatch(size -> size < ContractFieldWriter.MAX_FONT_SIZE);
    }

    @Test
    void unbrokenWordWiderThanTheFieldIsSplitAcrossLines() throws IOException {
        String representative = "Wout" + "Schattebout".repeat(4);

        Map<String, PrintedField> printed = printFields("Example BV", "Main Street 1", "Brussels", representative);

        assertPrintedCompletely(printed, "Example BV", "Main Street 1", "Brussels", representative);
    }

    @Test
    void detailsTooLongEvenAtTheSmallestFontSizeAreRejected() {
        String companyName = "Very Long Company Name ".repeat(30).strip();

        assertThatThrownBy(() -> signingService.generateFilledContract(director(companyName, "Main Street 1", "Brussels", "Jan Peeters")))
                .isInstanceOfSatisfying(KycException.class,
                        e -> assertThat(e.getCode()).isEqualTo(KycErrorCodes.CONTRACT_TEXT_TOO_LONG));
    }

    private Map<String, PrintedField> printFields(String companyName, String street, String city, String representative) throws IOException {
        byte[] pdf = signingService.generateFilledContract(director(companyName, street, city, representative));
        Map<String, PrintedField> printed = new LinkedHashMap<>();
        try (PDDocument document = Loader.loadPDF(pdf)) {
            for (var field : templateFields.entrySet()) {
                printed.put(field.getKey(), printedInside(document, field.getValue()));
            }
        }
        return printed;
    }

    private static void assertPrintedCompletely(Map<String, PrintedField> printed, String companyName, String street,
                                                String city, String representative) {
        String identification = SigningService.IDENTIFICATION_CONTENT.formatted(
                companyName, street + ", " + POSTAL_CODE + " " + city, COMPANY_NUMBER, "Director", representative);
        assertThat(withoutWhitespace(printed.get("company").text())).isEqualTo(withoutWhitespace(companyName));
        assertThat(withoutWhitespace(printed.get("identification").text())).isEqualTo(withoutWhitespace(identification));
        assertThat(withoutWhitespace(printed.get("representative").text())).isEqualTo(withoutWhitespace(representative));
        assertThat(withoutWhitespace(printed.get("title").text())).isEqualTo("Director");
    }

    /**
     * Collects the contract-font glyphs drawn wholly inside the field's clip rectangle (the widget
     * inset by 1pt), including their descenders. A line pushed below the field, or cut through by its
     * lower edge, is missing from the result. The template's own text (such as the invisible
     * "[INSERT NAME END-USER]" placeholder under the company field) uses other fonts and is ignored.
     */
    private static PrintedField printedInside(PDDocument document, TemplateField field) throws IOException {
        List<TextPosition> glyphs = new ArrayList<>();
        PDFTextStripper stripper = new PDFTextStripper() {
            @Override
            protected void processTextPosition(TextPosition text) {
                glyphs.add(text);
            }
        };
        stripper.setStartPage(field.pageIndex() + 1);
        stripper.setEndPage(field.pageIndex() + 1);
        stripper.getText(document);

        float pageHeight = document.getPage(field.pageIndex()).getMediaBox().getHeight();
        PDRectangle rect = field.rect();
        float left = rect.getLowerLeftX() + 1;
        float right = rect.getUpperRightX() - 1;
        float bottom = rect.getLowerLeftY() + 1;
        float top = rect.getUpperRightY() - 1;

        StringBuilder text = new StringBuilder();
        Set<Float> fontSizes = new TreeSet<>();
        for (TextPosition glyph : glyphs) {
            float baseline = pageHeight - glyph.getYDirAdj();
            float descent = -glyph.getFont().getFontDescriptor().getDescent() / 1000 * glyph.getFontSizeInPt();
            boolean inside = glyph.getFont().getName().endsWith("+Arimo")
                    && glyph.getXDirAdj() >= left
                    && glyph.getXDirAdj() + glyph.getWidthDirAdj() <= right
                    && baseline - descent >= bottom
                    && baseline <= top;
            if (inside) {
                text.append(glyph.getUnicode());
                fontSizes.add(glyph.getFontSizeInPt());
            }
        }
        return new PrintedField(text.toString(), fontSizes);
    }

    private static Director director(String companyName, String street, String city, String representative) {
        Company company = new Company("0208:1040700528", "1040700528", "BE1040700528", companyName);
        company.setAddress(city, POSTAL_CODE, street);
        return new Director(representative, company);
    }

    private static String withoutWhitespace(String value) {
        return value.replaceAll("\\s+", "");
    }
}
