package org.letspeppol.kyc.service.signing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.letspeppol.kyc.exception.KycErrorCodes;
import org.letspeppol.kyc.exception.KycException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContractFontTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "Łukasz Kamiński", "Żółć BV", "Ødegård & Søn", "Nguyễn Văn An", "Ελληνική Εταιρεία", "Общество БВ",
            "Café 't Hoekske ® – 50 € @ #1"
    })
    void keepsTextTheFontCanPrint(String value) {
        assertThat(ContractFont.printable(value)).isEqualTo(value);
    }

    @Test
    void composesAccentsAndDropsInvisibleCharacters() {
        assertThat(ContractFont.printable("  José Pe​eters\n\tBV­ ")).isEqualTo("José Peeters BV");
    }

    @Test
    void treatsAMissingValueAsEmpty() {
        assertThat(ContractFont.printable(null)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"株式会社", "Hello 👋", "नमस्ते"})
    void rejectsCharactersWithoutAGlyph(String value) {
        assertRejected(value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"חברה", "شركة", "Peeters א"})
    void rejectsRightToLeftScripts(String value) {
        assertRejected(value);
    }

    private static void assertRejected(String value) {
        assertThatThrownBy(() -> ContractFont.printable(value))
                .isInstanceOfSatisfying(KycException.class,
                        e -> assertThat(e.getCode()).isEqualTo(KycErrorCodes.CONTRACT_UNSUPPORTED_CHARACTERS));
    }
}
