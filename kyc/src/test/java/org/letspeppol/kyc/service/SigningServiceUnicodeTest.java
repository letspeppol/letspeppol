package org.letspeppol.kyc.service;

import com.itextpdf.kernel.pdf.PdfReader;
import com.itextpdf.kernel.pdf.StampingProperties;
import com.itextpdf.signatures.PdfSigner;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.text.PDFTextStripper;
import org.bouncycastle.asn1.x500.X500Name;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.letspeppol.kyc.exception.KycErrorCodes;
import org.letspeppol.kyc.exception.KycException;
import org.letspeppol.kyc.model.kbo.Company;
import org.letspeppol.kyc.model.kbo.Director;
import org.letspeppol.kyc.service.signing.PreSignatureContainer;
import org.mockito.InjectMocks;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(MockitoExtension.class)
class SigningServiceUnicodeTest {

    private static final int MAX_CONTRACT_BYTES = 200_000;

    @InjectMocks
    private SigningService signingService;

    @ParameterizedTest
    @CsvSource({
            "Example BV, Main Street 1, Brussels, Jan Peeters",
            "Żółć BV, Main Street 1, Brussels, Jan Peeters",
            "Example BV, Łąkowa 1, Poznań, Jan Peeters",
            "Example BV, Main Street 1, Brussels, Łukasz Kamiński",
            "Ελληνική Εταιρεία, Οδός Αθηνών 1, Αθήνα, Νίκος Παπαδόπουλος",
            "Общество БВ, Улица 1, Москва, Иван Петров"
    })
    void fillsAndFlattensContractWithASubsetOfTheContractFont(String companyName, String street, String city,
                                                              String representative) throws IOException {
        byte[] pdf = signingService.generateFilledContract(director(companyName, street, city, representative));

        assertThat(pdf.length).isLessThan(MAX_CONTRACT_BYTES);
        try (PDDocument document = Loader.loadPDF(pdf)) {
            assertThat(document.getNumberOfPages()).isEqualTo(18);
            assertThat(document.getDocumentCatalog().getAcroForm().getFields()).isEmpty();
            assertThat(new PDFTextStripper().getText(document).replaceAll("\\s+", " "))
                    .contains(companyName, street, city, representative, "1040.700.528", "Director");
            assertThat(type0FontsOnPages(document))
                    .isNotEmpty()
                    .allSatisfy(font -> {
                        assertThat(font.getName()).matches("[A-Z]{6}\\+Arimo");
                        assertThat(font.getDescendantFont().getFontDescriptor().getFontFile2()).isNotNull();
                        assertThat(font.isEmbedded()).isTrue();
                        assertThat(font.isDamaged()).isFalse();
                    });
        }
    }

    @Test
    void composesDecomposedAccentsBeforePrinting() throws IOException {
        byte[] pdf = signingService.generateFilledContract(director("Example BV", "Main Street 1", "Brussels", "José Peeters"));

        try (PDDocument document = Loader.loadPDF(pdf)) {
            assertThat(new PDFTextStripper().getText(document)).contains("José Peeters");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"株式会社 BV", "شركة ذات مسؤولية محدودة", "חברה בע\"מ"})
    void rejectsCompanyNamesTheContractCannotPrint(String companyName) {
        assertThatThrownBy(() -> signingService.generateFilledContract(director(companyName, "Main Street 1", "Brussels", "Jan Peeters")))
                .isInstanceOfSatisfying(KycException.class,
                        e -> assertThat(e.getCode()).isEqualTo(KycErrorCodes.CONTRACT_UNSUPPORTED_CHARACTERS));
    }

    @Test
    void rendersUnicodeNamesInSignatureAppearance() throws Exception {
        byte[] contract = signingService.generateFilledContract(director("Example BV", "Main Street 1", "Brussels", "Jan Peeters"));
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
            assertThat(type0FontsOnPages(document))
                    .hasSizeGreaterThanOrEqualTo(2)
                    .allSatisfy(font -> {
                        assertThat(font.getName()).matches("[A-Z]{6}\\+Arimo");
                        assertThat(font.isEmbedded()).isTrue();
                        assertThat(font.isDamaged()).isFalse();
                    });
        }
    }

    @Test
    void signatureDateIsBrusselsTimeWithItsOffset() {
        X500Name signer = new X500Name("CN=Łukasz Kamiński,SURNAME=Kamiński,GIVENNAME=Łukasz,SERIALNUMBER=85010112345,C=BE");
        Director director = director("Żółć BV", "Main Street 1", "Brussels", "Łukasz Kamiński");

        assertThat(SigningService.getSignatureContent(signer, director, Instant.parse("2026-07-01T12:00:00Z")))
                .isEqualTo("""
                        Digitally signed by Łukasz Kamiński [85010112345]
                        Date: 01-07-2026 14:00:00 +02:00
                        Company: Żółć BV [0208:1040700528]
                        Director: Łukasz Kamiński""");
        assertThat(SigningService.getSignatureContent(signer, director, Instant.parse("2026-01-15T12:00:00Z")))
                .contains("Date: 15-01-2026 13:00:00 +01:00");
    }

    @Test
    void rejectsAnEidNameTheSignatureCannotPrint() {
        X500Name signer = new X500Name("CN=田中 太郎,SURNAME=田中,GIVENNAME=太郎,SERIALNUMBER=85010112345,C=BE");
        Director director = director("Example BV", "Main Street 1", "Brussels", "Jan Peeters");

        assertThatThrownBy(() -> SigningService.getSignatureContent(signer, director, Instant.now()))
                .isInstanceOfSatisfying(KycException.class,
                        e -> assertThat(e.getCode()).isEqualTo(KycErrorCodes.CONTRACT_UNSUPPORTED_CHARACTERS));
    }

    private static Director director(String companyName, String street, String city, String representative) {
        Company company = new Company("0208:1040700528", "1040700528", "BE1040700528", companyName);
        company.setAddress(city, "1000", street);
        return new Director(representative, company);
    }

    private static List<PDType0Font> type0FontsOnPages(PDDocument document) throws IOException {
        List<PDType0Font> fonts = new ArrayList<>();
        Set<COSBase> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (var page : document.getPages()) {
            collectType0Fonts(page.getResources(), fonts, visited);
        }
        return fonts;
    }

    private static void collectType0Fonts(PDResources resources, List<PDType0Font> fonts, Set<COSBase> visited) throws IOException {
        if (resources == null || !visited.add(resources.getCOSObject())) {
            return;
        }
        for (var fontName : resources.getFontNames()) {
            if (resources.getFont(fontName) instanceof PDType0Font font) {
                fonts.add(font);
            }
        }
        for (var name : resources.getXObjectNames()) {
            if (resources.getXObject(name) instanceof PDFormXObject form) {
                collectType0Fonts(form.getResources(), fonts, visited);
            }
        }
    }
}
