package org.taskplan.server.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TextSearchTest {

    @Test
    void tokensKeepSupplementaryPlaneLettersAndDigits() {
        assertThat(TextSearch.tokenize("a𝐀b 𠀋, x𝟏")).containsExactly("a𝐀b", "𠀋", "x𝟏");
        // DESERET CAPITAL LONG I lowercases to the small letter, both outside the basic plane
        assertThat(TextSearch.tokenize("𐐀")).containsExactly("𐐨");
    }

    @Test
    void supplementaryPlaneSymbolsAndLoneSurrogatesSeparateTokens() {
        assertThat(TextSearch.tokenize("a😀b\uD835c")).containsExactly("a", "b", "c");
    }
}
