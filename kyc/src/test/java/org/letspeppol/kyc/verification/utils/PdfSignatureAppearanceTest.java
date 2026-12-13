package org.letspeppol.kyc.verification.utils;

import com.itextpdf.kernel.pdf.PdfDictionary;
import com.itextpdf.kernel.pdf.PdfName;
import com.itextpdf.kernel.pdf.PdfReader;
import com.itextpdf.kernel.pdf.StampingProperties;
import com.itextpdf.signatures.IExternalSignatureContainer;
import com.itextpdf.signatures.PdfSigner;
import com.itextpdf.signatures.SignerProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.letspeppol.kyc.model.kbo.Company;
import org.letspeppol.kyc.model.kbo.Director;
import org.letspeppol.kyc.service.SigningService;
import org.mockito.InjectMocks;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.letspeppol.kyc.service.SigningService.SIGNATURE_CONTENT;
import static org.letspeppol.kyc.service.SigningService.getSignerProperties;

@ExtendWith(MockitoExtension.class)
public class PdfSignatureAppearanceTest {

    @InjectMocks
    private SigningService signingService;

    @Test
    public void fillPdf() throws Exception {
        Company company = new Company("0208:1234567890", "1234567890", "BE1234567890", "Banana Corp");
        company.setAddress("Brullelijk", "1234", "Kerkstraat 42");
        byte[] contract = signingService.generateFilledContract(new Director("Wout Schattebout", company));
        Files.write(debugOutput("contract_en_filled.pdf").toPath(), contract);
    }

    private static File debugOutput(String fileName) throws IOException {
        Path dir = Path.of("build", "debug");
        Files.createDirectories(dir);
        return dir.resolve(fileName).toFile();
    }

    @Test
    public void generatePdf() throws Exception {
        File preparedPdf = debugOutput("contract_en_prepared.pdf");
        try (InputStream resource = getClass().getResourceAsStream("/docs/LetsPeppol_contract_template.pdf");
             PdfReader pdfReader = new PdfReader(resource);
             OutputStream outputStream = new FileOutputStream(preparedPdf)) {

            PdfSigner signer = new PdfSigner(pdfReader, outputStream, new StampingProperties().useAppendMode());

            String content = SIGNATURE_CONTENT.formatted(
                    "Wout Schattebout Meteenenormelangenaamdielimietentest",
                    "860807344109",
                    "09/09/2025 15:21:11",
                    "Big Bad Bunny Boss Bringing Banana Boat Business Bv",
                    "01234556789",
                    "Wout Peter Schattebout Meteenenormelangenaamdielimietentest"
            );

            SignerProperties signerProperties = getSignerProperties(content);
            signer.setSignerProperties(signerProperties);
            signer.signExternalContainer(new TestSignatureContainer(), 1600);
        }
    }

    public static class TestSignatureContainer implements IExternalSignatureContainer {
        private PdfDictionary sigDic;

        public TestSignatureContainer() {
            sigDic = new PdfDictionary();
            sigDic.put(PdfName.Filter, PdfName.Adobe_PPKLite);
            sigDic.put(PdfName.SubFilter, PdfName.Adbe_pkcs7_detached);
        }

        @Override
        public byte[] sign(InputStream data) {
            return new byte[0];
        }

        @Override
        public void modifySigningDictionary(PdfDictionary signDic) {
            signDic.putAll(sigDic);
        }
    }

}
