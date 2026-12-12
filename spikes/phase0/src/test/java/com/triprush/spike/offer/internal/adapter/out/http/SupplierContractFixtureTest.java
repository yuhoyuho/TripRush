package com.triprush.spike.offer.internal.adapter.out.http;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.triprush.spike.offer.internal.adapter.out.http.SupplierContract.Request;
import com.triprush.spike.offer.internal.adapter.out.http.SupplierContract.Result;
import com.triprush.spike.offer.internal.adapter.out.http.SupplierContract.Violation;
import com.triprush.spike.offer.internal.domain.TotalPrice;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.RestClient;

/** §14.2 contract-fixture: PROJECT_PLAN 5.4 fixtures served by WireMock and judged by the contract rules. */
class SupplierContractFixtureTest {
    static final Request OFFERS = new Request("supplier-stay-42", "2026-12-20", "2026-12-22", 2, null, null);
    static final Request RECHECK = new Request("supplier-stay-42", "2026-12-20", "2026-12-22", 2, "room-1", "rate-1");
    static WireMockServer wiremock;
    static RestClient rest;

    static byte[] fixture(String name) throws IOException {
        try (InputStream in = SupplierContractFixtureTest.class.getResourceAsStream("/supplier/" + name)) {
            return in.readAllBytes();
        }
    }

    @BeforeAll
    static void start() {
        wiremock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wiremock.start();
        rest = RestClient.create(wiremock.baseUrl());
    }

    @AfterAll
    static void stop() {
        wiremock.stop();
    }

    byte[] served(String name, boolean recheck) throws IOException {
        String path = "/supplier/v1/stays/supplier-stay-42/" + (recheck ? "price-check" : "offers");
        var response = aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(fixture(name));
        wiremock.resetAll();
        wiremock.stubFor(recheck ? post(path).willReturn(response) : get(path + "?checkIn=2026-12-20&checkOut=2026-12-22&guests=2").willReturn(response));
        return recheck
                ? rest.post().uri(path).body(Map.of("roomId", "room-1", "rateId", "rate-1")).retrieve().body(byte[].class)
                : rest.get().uri(path + "?checkIn=2026-12-20&checkOut=2026-12-22&guests=2").retrieve().body(byte[].class);
    }

    @ParameterizedTest
    @CsvSource({"valid/offers-available.json,false,AVAILABLE", "valid/offers-no-inventory.json,false,SOLD_OUT",
            "valid/recheck-available.json,true,AVAILABLE", "valid/recheck-no-inventory.json,true,SOLD_OUT",
            "valid/recheck-rate-removed.json,true,RATE_REMOVED"})
    void validFixturesMapToPublicStates(String name, boolean recheck, Result expected) throws IOException {
        byte[] body = served(name, recheck);
        assertThat(recheck ? SupplierContract.recheck(body, RECHECK) : SupplierContract.offers(body, OFFERS))
                .isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"offers-duplicate-key.json", "offers-guests-mismatch.json", "offers-amount-number.json",
            "offers-duplicate-room.json", "offers-mixed-bad-price.json", "offers-available-without-sellable.json"})
    void invalidOfferFixturesRejectWholeResponse(String name) throws IOException {
        byte[] body = served("invalid/" + name, false);
        assertThatThrownBy(() -> SupplierContract.offers(body, OFFERS)).isInstanceOf(Violation.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"recheck-removed-with-price.json", "recheck-rate-mismatch.json",
            "recheck-unsupported-currency.json", "recheck-missing-price.json", "recheck-malformed.json"})
    void invalidRecheckFixturesRejectWholeResponse(String name) throws IOException {
        byte[] body = served("invalid/" + name, true);
        assertThatThrownBy(() -> SupplierContract.recheck(body, RECHECK)).isInstanceOf(Violation.class);
    }

    @Test
    void oversizedBodyIsRejectedBeforeParsing() {
        byte[] body = new byte[SupplierContract.MAX_BODY + 1];
        assertThatThrownBy(() -> SupplierContract.offers(body, OFFERS)).hasMessage("body_too_large");
    }

    @ParameterizedTest
    @CsvSource({"240000,KRW", "240000.00,KRW", "999999999999,KRW", "999999999999.99,USD", "0.01,USD", "1.5,USD"})
    void amountsWithinContract(String amount, String currency) {
        assertThat(TotalPrice.parse(amount, currency, TotalPrice.BASIS).amount()).isPositive();
    }

    @ParameterizedTest
    @CsvSource({"240000.01,KRW", "0,KRW", "0.00,USD", "-1,KRW", "1e5,KRW", "' 1',KRW", "01,KRW", "+1,KRW",
            "1000000000000,KRW", "1.001,USD", "1.0000000,USD", "1,EUR", "1,krw"})
    void amountsOutsideContract(String amount, String currency) {
        assertThatThrownBy(() -> TotalPrice.parse(amount, currency, TotalPrice.BASIS))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void basisAndComparisonRules() {
        assertThatThrownBy(() -> TotalPrice.parse("1", "KRW", "PER_NIGHT")).isInstanceOf(IllegalArgumentException.class);
        TotalPrice shown = TotalPrice.parse("240000", "KRW", TotalPrice.BASIS);
        assertThat(shown.compareSameCurrency(TotalPrice.parse("240000.00", "KRW", TotalPrice.BASIS))).isZero();
        assertThat(shown.compareSameCurrency(TotalPrice.parse("255000", "KRW", TotalPrice.BASIS))).isNegative();
        assertThatThrownBy(() -> shown.compareSameCurrency(TotalPrice.parse("240000", "USD", TotalPrice.BASIS)))
                .isInstanceOf(IllegalStateException.class);
    }
}
