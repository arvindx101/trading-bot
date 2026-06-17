package com.stock.tradingbot.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class AlpacaClientUnitTest {

    @Test
    void roundsPricesToTwoDecimals() {
        assertThat(AlpacaClient.round2(63.17156)).isEqualTo(63.17);
        assertThat(AlpacaClient.round2(100.0 * (1 - 3.0 / 100))).isEqualTo(97.0);
        assertThat(AlpacaClient.round2(100.0 * (1 + 5.0 / 100))).isEqualTo(105.0);
    }

    @Test
    void formatsWholeShareQtyAsInteger() {
        assertThat(AlpacaClient.fmtQty(79.0)).isEqualTo("79");
        assertThat(AlpacaClient.fmtQty(1.0)).isEqualTo("1");
    }

    @Test
    void formatsFractionalQtyAsDecimal() {
        assertThat(AlpacaClient.fmtQty(2.5)).isEqualTo("2.5");
    }
}
