package com.triprush.offer.internal.application;

import com.triprush.offer.Money;
import com.triprush.offer.OfferQuery;
import com.triprush.offer.OfferResult;
import com.triprush.offer.PriceCheck;
import com.triprush.offer.PriceCheckResult;
import com.triprush.offer.Selection;
import com.triprush.offer.StayConditions;
import com.triprush.offer.internal.domain.PriceComparison;
import java.time.Clock;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * Offer lookup and price re-check use cases (DOMAIN_RULES 판단표). Pre-checks (mapping, budget) run before the port,
 * so a missing mapping or an exhausted budget never reaches the supplier. No DB transaction is open here.
 */
public class OfferService implements OfferQuery, PriceCheck {
    private final SupplierStayMappings mappings;
    private final SupplierOfferPort port;
    private final Clock clock;
    private final long minimumStartNanos;

    public OfferService(SupplierStayMappings mappings, SupplierOfferPort port, Clock clock, long minimumStartNanos) {
        this.mappings = mappings;
        this.port = port;
        this.clock = clock;
        this.minimumStartNanos = minimumStartNanos;
    }

    @Override
    public OfferResult find(long stayId, StayConditions conditions, LongSupplier remainingNanos) {
        Optional<String> supplierStayId = mappings.supplierStayId(stayId);
        if (supplierStayId.isEmpty()) {
            return new OfferResult.Unknown(OfferResult.Reason.MAPPING_MISSING);
        }
        if (!canStart(remainingNanos)) {
            return new OfferResult.Unknown(OfferResult.Reason.BUDGET_EXHAUSTED);
        }
        return switch (port.offers(new SupplierQuery(supplierStayId.get(), conditions), remainingNanos)) {
            case OffersReply.Rooms rooms when !rooms.sellable().isEmpty() -> new OfferResult.Available(rooms.sellable());
            case OffersReply.Rooms rooms -> new OfferResult.Unknown(OfferResult.Reason.SUPPLIER_FAILURE);
            case OffersReply.NoInventory none -> new OfferResult.SoldOut();
            case OffersReply.Failed failed -> new OfferResult.Unknown(failed.kind() == FailureKind.BUDGET_EXHAUSTED
                    ? OfferResult.Reason.BUDGET_EXHAUSTED : OfferResult.Reason.SUPPLIER_FAILURE);
        };
    }

    @Override
    public PriceCheckResult check(long stayId, StayConditions conditions, Selection selection, Money displayedPrice,
            LongSupplier remainingNanos) {
        Optional<String> supplierStayId = mappings.supplierStayId(stayId);
        if (supplierStayId.isEmpty()) {
            return new PriceCheckResult.Unavailable(PriceCheckResult.Reason.MAPPING_MISSING);
        }
        if (!canStart(remainingNanos)) {
            return new PriceCheckResult.Unavailable(PriceCheckResult.Reason.BUDGET_EXHAUSTED);
        }
        RecheckReply reply = port.recheck(new SupplierQuery(supplierStayId.get(), conditions), selection, remainingNanos);
        return switch (reply) {
            case RecheckReply.Available available -> compare(displayedPrice, available.price());
            case RecheckReply.NoInventory none ->
                    new PriceCheckResult.SoldOut(PriceCheckResult.SoldOutReason.NO_INVENTORY, clock.instant());
            case RecheckReply.RateRemoved removed ->
                    new PriceCheckResult.SoldOut(PriceCheckResult.SoldOutReason.RATE_REMOVED, clock.instant());
            case RecheckReply.InvalidSelection invalid -> new PriceCheckResult.InvalidSelection();
            case RecheckReply.Failed failed -> new PriceCheckResult.Unavailable(failed.kind() == FailureKind.BUDGET_EXHAUSTED
                    ? PriceCheckResult.Reason.BUDGET_EXHAUSTED : PriceCheckResult.Reason.SUPPLIER_FAILURE);
        };
    }

    private PriceCheckResult compare(Money displayed, Money current) {
        return switch (PriceComparison.compare(displayed, current)) {
            case SAME -> new PriceCheckResult.Confirmed(clock.instant(), current);
            case INCREASED -> new PriceCheckResult.PriceChanged(PriceCheckResult.Direction.INCREASED, clock.instant(), current);
            case DECREASED -> new PriceCheckResult.PriceChanged(PriceCheckResult.Direction.DECREASED, clock.instant(), current);
            case CURRENCY_MISMATCH -> new PriceCheckResult.Unavailable(PriceCheckResult.Reason.CURRENCY_MISMATCH);
        };
    }

    private boolean canStart(LongSupplier remainingNanos) {
        long remaining = remainingNanos.getAsLong();
        return remaining > 0 && remaining >= minimumStartNanos;
    }
}
