package org.letspeppol.kyc.service;

import com.itextpdf.kernel.pdf.PdfReader;
import com.itextpdf.kernel.pdf.StampingProperties;
import com.itextpdf.signatures.PdfSigner;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.letspeppol.kyc.model.kbo.Company;
import org.letspeppol.kyc.model.kbo.Director;
import org.letspeppol.kyc.service.signing.PreSignatureContainer;
import org.mockito.InjectMocks;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(MockitoExtension.class)
class SigningServiceUnicodeTest {

    @InjectMocks
    private SigningService signingService;

    @ParameterizedTest
    @CsvSource({
            "Example BV, Main Street 1, Brussels, Jan Peeters",
            "Żółć BV, Main Street 1, Brussels, Jan Peeters",
            "Example BV, Łąkowa 1, Poznań, Jan Peeters",
            "Example BV, Main Street 1, Brussels, Łukasz Kamiński"
    })
    void fillsAndFlattensContractWithEmbeddedUnicodeFont(String companyName, String street, String city,
                                                       String representative) throws IOException {
        Company company = new Company("0208:1040700528", "1040700528", "BE1040700528", companyName);
        company.setAddress(city, "1000", street);

        byte[] pdf = signingService.generateFilledContract(new Director(representative, company));

        try (PDDocument document = Loader.loadPDF(pdf)) {
            assertThat(document.getNumberOfPages()).isEqualTo(18);
            assertThat(document.getDocumentCatalog().getAcroForm().getFields()).isEmpty();
            assertThat(new PDFTextStripper().getText(document).replaceAll("\\s+", " "))
                    .contains(companyName, street, city, representative, "1040.700.528", "Director");
            assertEmbeddedDejaVuSans(document);
        }
    }

    @Test
    void rendersUnicodeNamesInSignatureAppearance() throws Exception {
        Company company = new Company("0208:1040700528", "1040700528", "BE1040700528", "Example BV");
        company.setAddress("Brussels", "1000", "Main Street 1");
        byte[] contract = signingService.generateFilledContract(new Director("Jan Peeters", company));
        String signatureContent = "Digitally signed by Łukasz Kamiński\nCompany: Żółć BV";
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        try (PdfReader reader = new PdfReader(new ByteArrayInputStream(contract))) {
            PdfSigner signer = new PdfSigner(reader, output, new StampingProperties().useAppendMode());
            signer.setSignerProperties(SigningService.getSignerProperties(signatureContent));
            signer.signExternalContainer(new PreSignatureContainer(), 16000);
        }

        try (PDDocument document = Loader.loadPDF(output.toByteArray())) {
            // PDFTextStripper reads page content, not annotation appearances. Flatten only this test copy.
            document.getDocumentCatalog().getAcroForm().flatten();
            assertThat(new PDFTextStripper().getText(document)).contains("Łukasz Kamiński", "Żółć BV");
        }
    }

    private static void assertEmbeddedDejaVuSans(PDDocument document) throws IOException {
        for (var page : document.getPages()) {
            if (hasEmbeddedDejaVuSans(page.getResources())) {
                return;
            }
        }
        throw new AssertionError("Expected an embedded DejaVu Sans Type 0 font in the flattened PDF");
    }

    private static boolean hasEmbeddedDejaVuSans(PDResources resources) throws IOException {
        if (resources == null) {
            return false;
        }
        for (var fontName : resources.getFontNames()) {
            var font = resources.getFont(fontName);
            if (font instanceof PDType0Font && font.getName().contains("DejaVuSans") && font.isEmbedded()) {
                return true;
            }
        }
        for (var name : resources.getXObjectNames()) {
            if (resources.getXObject(name) instanceof PDFormXObject form && hasEmbeddedDejaVuSans(form.getResources())) {
                return true;
            }
        }
        return false;
    }
}
