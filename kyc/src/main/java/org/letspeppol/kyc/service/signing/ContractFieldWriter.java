package org.letspeppol.kyc.service.signing;

import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget;
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm;
import org.apache.pdfbox.pdmodel.interactive.form.PDTextField;
import org.letspeppol.kyc.exception.KycErrorCodes;
import org.letspeppol.kyc.exception.KycException;

import java.io.IOException;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Writes values into the contract template's text fields so that every line stays visible.
 * <p>
 * PDFBox clips field text to the widget and spaces multiline text by the font's bounding-box height,
 * so text that needs more lines than fit is silently cut off. This writer wraps the text itself,
 * steps the font size down from the template's 11pt until all lines fit, and hands PDFBox lines
 * that are already narrow enough, so PDFBox's own wrapping cannot add any.
 */
@Slf4j
public final class ContractFieldWriter {

    public static final float MAX_FONT_SIZE = 11f;
    public static final float MIN_FONT_SIZE = 7f;
    private static final float FONT_SIZE_STEP = 0.5f;
    private static final float GLYPH_SPACE_UNITS = 1000f;

    private final PDAcroForm form;
    private final PDFont font;
    private final String fontResourceName;
    private final float leadingPerPoint;
    private final float descentPerPoint;

    public ContractFieldWriter(PDAcroForm form, PDFont font) throws IOException {
        this.form = form;
        this.font = font;
        this.leadingPerPoint = font.getBoundingBox().getHeight() / GLYPH_SPACE_UNITS;
        this.descentPerPoint = -font.getFontDescriptor().getDescent() / GLYPH_SPACE_UNITS;
        PDResources resources = form.getDefaultResources();
        if (resources == null) {
            resources = new PDResources();
            form.setDefaultResources(resources);
        }
        this.fontResourceName = resources.add(font).getName();
    }

    public void write(String fieldName, String value) throws IOException {
        if (!(form.getField(fieldName) instanceof PDTextField field)) {
            throw new IllegalStateException("Template has no text field " + fieldName);
        }
        FieldBox box = FieldBox.of(field.getWidgets().getFirst());
        for (float size = MAX_FONT_SIZE; size >= MIN_FONT_SIZE; size -= FONT_SIZE_STEP) {
            List<String> lines = wrap(value, size, box.contentWidth());
            if (field.isMultiline() ? box.holds(lines.size(), leadingPerPoint * size, descentPerPoint * size) : lines.size() == 1) {
                field.setDefaultAppearance("/%s %s Tf 0 g".formatted(fontResourceName, String.format(Locale.ROOT, "%.1f", size)));
                field.setValue(String.join("\n", lines));
                return;
            }
        }
        log.warn("Contract field {} cannot hold {} characters at {}pt", fieldName, value.length(), MIN_FONT_SIZE);
        throw new KycException(KycErrorCodes.CONTRACT_TEXT_TOO_LONG);
    }

    private List<String> wrap(String text, float fontSize, float maxWidth) throws IOException {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        BreakIterator breaks = BreakIterator.getLineInstance(Locale.ROOT);
        breaks.setText(text);
        for (int start = breaks.first(), end = breaks.next(); end != BreakIterator.DONE; start = end, end = breaks.next()) {
            String word = text.substring(start, end);
            if (fits(line + word, fontSize, maxWidth)) {
                line.append(word);
                continue;
            }
            if (!line.isEmpty()) {
                lines.add(line.toString().stripTrailing());
                line.setLength(0);
            }
            while (!fits(word, fontSize, maxWidth)) {
                int split = longestFittingPrefix(word, fontSize, maxWidth);
                lines.add(word.substring(0, split));
                word = word.substring(split);
            }
            line.append(word);
        }
        if (!line.isEmpty()) {
            lines.add(line.toString().stripTrailing());
        }
        return lines;
    }

    private int longestFittingPrefix(String word, float fontSize, float maxWidth) throws IOException {
        int fitted = word.offsetByCodePoints(0, 1);
        while (fitted < word.length()) {
            int next = word.offsetByCodePoints(fitted, 1);
            if (!fits(word.substring(0, next), fontSize, maxWidth)) {
                break;
            }
            fitted = next;
        }
        return fitted;
    }

    private boolean fits(String text, float fontSize, float maxWidth) throws IOException {
        return font.getStringWidth(text.stripTrailing()) / GLYPH_SPACE_UNITS * fontSize < maxWidth;
    }

    /**
     * The widget geometry as PDFBox's AppearanceGeneratorHelper lays it out: a clip rectangle inset
     * by the border width (at least 1pt), a content rectangle inset by that again, and multiline text
     * whose first baseline sits one leading below the content top.
     */
    private record FieldBox(float width, float height, float padding) {

        static FieldBox of(PDAnnotationWidget widget) {
            PDRectangle rect = widget.getRectangle();
            float border = widget.getBorderStyle() == null ? 0 : widget.getBorderStyle().getWidth();
            return new FieldBox(rect.getWidth(), rect.getHeight(), Math.max(1, border));
        }

        float contentWidth() {
            return width - 4 * padding;
        }

        boolean holds(int lines, float leading, float descent) {
            float contentTop = height - 2 * padding;
            float lowestGlyphBottom = contentTop - lines * leading - descent;
            return lowestGlyphBottom >= padding;
        }
    }
}
