package com.triprush.offer.internal.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.triprush.offer.Money;
import com.triprush.offer.OfferItem;
import com.triprush.offer.OfferResult;
import com.triprush.offer.PriceCheckResult;
import com.triprush.offer.Selection;
import com.triprush.offer.StayConditions;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** PROJECT_PLAN 10절 Application Unit Test: Fake 포트로 판단표, 매핑 누락·예산 부족 시 호출 생략, 품절과 조회 불가 분리. */
@Tag("critical")
class OfferServiceTest {
    static final Instant NOW = Instant.parse("2026-12-08T09:00:00Z");
    static final StayConditions STAY = new StayConditions(LocalDate.parse("2026-12-20"), LocalDate.parse("2026-12-22"), 2);
    static final Selection SELECTION = new Selection("room-1", "rate-1");
    static final LongSupplier PLENTY = () -> TimeUnit.SECONDS.toNanos(4);

    final FakePort port = new FakePort();
    final OfferService service = new OfferService(id -> Optional.ofNullable(Map.of(42L, "supplier-stay-42").get(id)),
            port, Clock.fixed(NOW, ZoneOffset.UTC), TimeUnit.MILLISECONDS.toNanos(1));

    static Money krw(String amount) {
        return Money.parse(amount, "KRW", Money.BASIS);
    }

    @Test
    void missingMappingSkipsSupplierCall() {
        assertThat(service.find(7L, STAY, PLENTY)).isEqualTo(new OfferResult.Unknown(OfferResult.Reason.MAPPING_MISSING));
        assertThat(service.check(7L, STAY, SELECTION, krw("240000"), PLENTY))
                .isEqualTo(new PriceCheckResult.Unavailable(PriceCheckResult.Reason.MAPPING_MISSING));
        assertThat(port.calls).isZero();
    }

    @Test
    void insufficientBudgetSkipsSupplierCall() {
        LongSupplier tooLittle = () -> TimeUnit.MICROSECONDS.toNanos(10);
        assertThat(service.find(42L, STAY, tooLittle)).isEqualTo(new OfferResult.Unknown(OfferResult.Reason.BUDGET_EXHAUSTED));
        assertThat(service.check(42L, STAY, SELECTION, krw("240000"), () -> 0))
                .isEqualTo(new PriceCheckResult.Unavailable(PriceCheckResult.Reason.BUDGET_EXHAUSTED));
        assertThat(port.calls).isZero();
    }

    @Test
    void offersMapToAvailableSoldOutOrUnknown() {
        OfferItem item = new OfferItem("room-1", "rate-1", krw("240000"));
        port.offers = new OffersReply.Rooms(List.of(item));
        assertThat(service.find(42L, STAY, PLENTY)).isEqualTo(new OfferResult.Available(List.of(item)));
        assertThat(port.lastQuery).isEqualTo(new SupplierQuery("supplier-stay-42", STAY));

        port.offers = new OffersReply.NoInventory();
        assertThat(service.find(42L, STAY, PLENTY)).isEqualTo(new OfferResult.SoldOut());

        port.offers = new OffersReply.Failed(FailureKind.HTTP_STATUS);
        assertThat(service.find(42L, STAY, PLENTY)).isEqualTo(new OfferResult.Unknown(OfferResult.Reason.SUPPLIER_FAILURE));

        port.offers = new OffersReply.Failed(FailureKind.BUDGET_EXHAUSTED);
        assertThat(service.find(42L, STAY, PLENTY)).isEqualTo(new OfferResult.Unknown(OfferResult.Reason.BUDGET_EXHAUSTED));
        assertThat(port.calls).isEqualTo(4);
    }

    @Test
    void lateResultsAndResilienceRejectionsNeverCarryAPrice() {
        port.offers = new OffersReply.Failed(FailureKind.LATE_RESULT);
        assertThat(service.find(42L, STAY, PLENTY)).isEqualTo(new OfferResult.Unknown(OfferResult.Reason.BUDGET_EXHAUSTED));
        port.recheck = new RecheckReply.Failed(FailureKind.LATE_RESULT);
        assertThat(service.check(42L, STAY, SELECTION, krw("240000"), PLENTY))
                .isEqualTo(new PriceCheckResult.Unavailable(PriceCheckResult.Reason.BUDGET_EXHAUSTED));
        for (FailureKind rejected : List.of(FailureKind.CIRCUIT_OPEN, FailureKind.BULKHEAD_FULL)) {
            port.offers = new OffersReply.Failed(rejected);
            assertThat(service.find(42L, STAY, PLENTY))
                    .isEqualTo(new OfferResult.Unknown(OfferResult.Reason.SUPPLIER_FAILURE));
            port.recheck = new RecheckReply.Failed(rejected);
            assertThat(service.check(42L, STAY, SELECTION, krw("240000"), PLENTY))
                    .isEqualTo(new PriceCheckResult.Unavailable(PriceCheckResult.Reason.SUPPLIER_FAILURE));
        }
    }

    @Test
    void recheckDecisionTable() {
        port.recheck = new RecheckReply.Available(krw("240000.00"));
        assertThat(service.check(42L, STAY, SELECTION, krw("240000"), PLENTY))
                .isEqualTo(new PriceCheckResult.Confirmed(NOW, krw("240000.00")));

        port.recheck = new RecheckReply.Available(krw("255000"));
        assertThat(service.check(42L, STAY, SELECTION, krw("240000"), PLENTY)).isEqualTo(
                new PriceCheckResult.PriceChanged(PriceCheckResult.Direction.INCREASED, NOW, krw("255000")));

        port.recheck = new RecheckReply.Available(krw("230000"));
        assertThat(service.check(42L, STAY, SELECTION, krw("240000"), PLENTY)).isEqualTo(
                new PriceCheckResult.PriceChanged(PriceCheckResult.Direction.DECREASED, NOW, krw("230000")));

        port.recheck = new RecheckReply.NoInventory();
        assertThat(service.check(42L, STAY, SELECTION, krw("240000"), PLENTY))
                .isEqualTo(new PriceCheckResult.SoldOut(PriceCheckResult.SoldOutReason.NO_INVENTORY, NOW));

        port.recheck = new RecheckReply.RateRemoved();
        assertThat(service.check(42L, STAY, SELECTION, krw("240000"), PLENTY))
                .isEqualTo(new PriceCheckResult.SoldOut(PriceCheckResult.SoldOutReason.RATE_REMOVED, NOW));

        port.recheck = new RecheckReply.InvalidSelection();
        assertThat(service.check(42L, STAY, SELECTION, krw("240000"), PLENTY)).isEqualTo(new PriceCheckResult.InvalidSelection());

        port.recheck = new RecheckReply.Failed(FailureKind.CONTRACT_VIOLATION);
        assertThat(service.check(42L, STAY, SELECTION, krw("240000"), PLENTY))
                .isEqualTo(new PriceCheckResult.Unavailable(PriceCheckResult.Reason.SUPPLIER_FAILURE));
        assertThat(port.lastSelection).isEqualTo(SELECTION);
    }

    @Test
    void differentCurrencyFromValidSupplierIsUnavailableWithoutPrice() {
        port.recheck = new RecheckReply.Available(Money.parse("240000.00", "USD", Money.BASIS));
        assertThat(service.check(42L, STAY, SELECTION, krw("240000"), PLENTY))
                .isEqualTo(new PriceCheckResult.Unavailable(PriceCheckResult.Reason.CURRENCY_MISMATCH));
    }

    static final class FakePort implements SupplierOfferPort {
        int calls;
        SupplierQuery lastQuery;
        Selection lastSelection;
        OffersReply offers = new OffersReply.NoInventory();
        RecheckReply recheck = new RecheckReply.NoInventory();

        @Override
        public OffersReply offers(SupplierQuery query, LongSupplier remainingNanos) {
            calls++;
            lastQuery = query;
            return offers;
        }

        @Override
        public RecheckReply recheck(SupplierQuery query, Selection selection, LongSupplier remainingNanos) {
            calls++;
            lastQuery = query;
            lastSelection = selection;
            return recheck;
        }
    }
}
