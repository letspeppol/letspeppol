package org.letspeppol.kyc.service.signing;

import com.itextpdf.io.font.FontProgramFactory;
import com.itextpdf.io.font.PdfEncodings;
import com.itextpdf.kernel.font.PdfFont;
import com.itextpdf.kernel.font.PdfFontFactory;
import lombok.extern.slf4j.Slf4j;
import org.apache.fontbox.ttf.CmapLookup;
import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TTFSubsetter;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.letspeppol.kyc.exception.KycErrorCodes;
import org.letspeppol.kyc.exception.KycException;
import org.springframework.core.io.ClassPathResource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.text.Normalizer;
import java.util.BitSet;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * The single font used for everything the contract prints: the filled-in form fields and the
 * signature appearance. Arimo has the same advance widths as Helvetica, the template's field font,
 * so text wraps as the template was designed while covering Latin, Greek and Cyrillic scripts.
 */
@Slf4j
public final class ContractFont {

    static final String RESOURCE = "fonts/Arimo-Regular.ttf";
    // The tables PDFBox's own subsetter keeps (outlines, metrics, hinting), plus the ones PDFBox needs to
    // embed the result as a complete font. Layout tables such as GPOS or hdmx would be copied whole.
    private static final List<String> SUBSET_TABLES = List.of(
            "head", "hhea", "maxp", "OS/2", "name", "cmap", "post", "glyf", "loca", "hmtx", "cvt ", "fpgm", "prep", "gasp");

    private static final byte[] FONT_PROGRAM = readResource();
    private static final BitSet SUPPORTED_CODE_POINTS = supportedCodePoints();

    private ContractFont() {
    }

    /**
     * Embeds a copy of the font cut down to the characters of {@code texts}.
     * <p>
     * PDFBox's own subsetting ({@code PDType0Font.load(..., true)}) does not work for form fields: the
     * appearance generator re-reads the font from the form's resources, that copy never records which
     * glyphs it drew, and the font is saved without glyphs or a ToUnicode map. A font program that is
     * already a subset can be embedded whole, which PDFBox's form handling supports.
     */
    public static PDType0Font embedSubset(PDDocument document, Collection<String> texts) throws IOException {
        return PDType0Font.load(document, new ByteArrayInputStream(subsetProgram(texts)), false);
    }

    /**
     * The font for the iText signature appearance, cut down to {@code text} the same way. iText's own
     * subset of Arimo has a glyph table that PDFBox cannot read, so the subset is embedded as is.
     */
    public static PdfFont forSignatureAppearance(String text) throws IOException {
        PdfFont font = PdfFontFactory.createFont(FontProgramFactory.createFont(subsetProgram(List.of(text))),
                PdfEncodings.IDENTITY_H, PdfFontFactory.EmbeddingStrategy.FORCE_EMBEDDED);
        font.setSubset(false);
        return font;
    }

    private static byte[] subsetProgram(Collection<String> texts) throws IOException {
        Set<Integer> codePoints = new TreeSet<>();
        codePoints.add((int) ' ');
        texts.forEach(text -> text.codePoints().forEach(codePoints::add));
        ByteArrayOutputStream subset = new ByteArrayOutputStream();
        try (TrueTypeFont font = parse()) {
            TTFSubsetter subsetter = new TTFSubsetter(font, SUBSET_TABLES);
            subsetter.setPrefix(subsetTag(codePoints));
            subsetter.addAll(codePoints);
            subsetter.writeToStream(subset);
        }
        return subset.toByteArray();
    }

    /**
     * Normalizes a value for printing and rejects what the contract cannot show faithfully: characters
     * the font has no glyph for (PDFBox would fail, iText would silently drop them) and right-to-left
     * scripts (neither library reorders or shapes them, so the name would print garbled).
     */
    public static String printable(String value) {
        String normalized = Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFC)
                .replaceAll("\\p{Cf}", "")
                .replaceAll("[\\p{Z}\\p{Cc}]+", " ")
                .strip();
        normalized.codePoints()
                .filter(codePoint -> !isPrintable(codePoint))
                .findFirst()
                .ifPresent(codePoint -> {
                    log.warn("Contract text contains unsupported character U+{}", "%04X".formatted(codePoint));
                    throw new KycException(KycErrorCodes.CONTRACT_UNSUPPORTED_CHARACTERS);
                });
        return normalized;
    }

    private static boolean isPrintable(int codePoint) {
        byte direction = Character.getDirectionality(codePoint);
        return direction != Character.DIRECTIONALITY_RIGHT_TO_LEFT
                && direction != Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
                && SUPPORTED_CODE_POINTS.get(codePoint);
    }

    private static byte[] readResource() {
        try (InputStream in = new ClassPathResource(RESOURCE).getInputStream()) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read contract font " + RESOURCE, e);
        }
    }

    private static TrueTypeFont parse() throws IOException {
        return new TTFParser().parse(new RandomAccessReadBuffer(FONT_PROGRAM));
    }

    /** The six-letter tag PDF requires in the name of a subset font, derived from the characters it holds. */
    private static String subsetTag(Set<Integer> codePoints) {
        long hash = Integer.toUnsignedLong(codePoints.hashCode());
        StringBuilder tag = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            tag.append((char) ('A' + hash % 26));
            hash /= 26;
        }
        return tag.append('+').toString();
    }

    private static BitSet supportedCodePoints() {
        try (TrueTypeFont font = parse()) {
            CmapLookup cmap = font.getUnicodeCmapLookup();
            BitSet supported = new BitSet();
            for (int codePoint = 0; codePoint <= Character.MAX_CODE_POINT; codePoint++) {
                if (cmap.getGlyphId(codePoint) != 0) {
                    supported.set(codePoint);
                }
            }
            return supported;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the character map of " + RESOURCE, e);
        }
    }
}
